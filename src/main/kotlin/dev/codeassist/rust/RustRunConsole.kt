package dev.codeassist.rust

import dev.ide.platform.ServiceKey
import dev.ide.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64

/**
 * The Cargo run transcript.
 *
 * Cargo runs in CodeAssist's isolated build process, while the overlay composes in the main process. A
 * `StateFlow` cannot cross that boundary, so the authoritative transcript lives in the plugin's shared data
 * directory: the engine writes it here, the UI polls it, and UI input is appended to a second file that the
 * engine's input watcher drains into the child's stdin.
 */
class RustRunConsole(private val dataDir: Path) {

    data class Snapshot(
        val visible: Boolean = false,
        val title: String = "",
        val output: String = "",
        val running: Boolean = false,
        val acceptingInput: Boolean = false,
        val ok: Boolean? = null,
    )

    private val stateFile: Path get() = dataDir.resolve(STATE_FILE)
    private val inputFile: Path get() = dataDir.resolve(INPUT_FILE)

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    private val lock = Any()
    private val pendingLock = Any()
    private val pending = ArrayDeque<String>()
    private var stdin: OutputStream? = null
    private var inputOffset = 0L

    @Volatile
    private var watcherActive = false
    private var watcher: Thread? = null

    init {
        Files.createDirectories(dataDir)
    }

    /** Begin a session. Input is only useful for `run`/`test`, never for a plain `check`. */
    fun begin(title: String, acceptsInput: Boolean) {
        synchronized(lock) {
            stdin = null
            inputOffset = 0
        }
        synchronized(pendingLock) { pending.clear() }
        runCatching { Files.write(inputFile, ByteArray(0)) }
        _state.value = Snapshot(visible = true, title = title, running = true, acceptingInput = false)
        if (acceptsInput) _state.update { it.copy(acceptingInput = true) }
        publish(_state.value)
        startInputWatcher()
        log.info("run console begin: $title (input=$acceptsInput)")
    }

    /** Called from Cargo's stdout drain thread, so it must stay cheap and thread-safe. */
    fun append(line: String) {
        if (line.isEmpty()) return
        _state.update { state ->
            if (!state.visible) state else state.copy(output = bound(state.output + line + "\n"))
        }
        publish(_state.value)
    }

    /** Attach the live process stdin while Cargo (and the child it runs) is alive. */
    fun attachStdin(stream: OutputStream) {
        synchronized(lock) { stdin = stream }
        _state.update { it.copy(acceptingInput = true) }
        val queued = synchronized(pendingLock) {
            val items = pending.toList()
            pending.clear()
            items
        }
        queued.forEach { writeTo(stream, it) }
        publish(_state.value)
    }

    fun detachStdin() {
        synchronized(lock) { stdin = null }
        _state.update { it.copy(acceptingInput = false) }
        publish(_state.value)
    }

    /** Send a line directly (used in-process, e.g. tests); the overlay writes to the input file instead. */
    fun sendInput(text: String): Boolean {
        if (text.isEmpty()) return false
        val stream = synchronized(lock) { stdin.takeIf { _state.value.acceptingInput } }
        if (stream == null) {
            append("(input is no longer available)")
            return false
        }
        return writeTo(stream, text)
    }

    fun finish(ok: Boolean) {
        synchronized(lock) { stdin = null }
        watcherActive = false
        watcher?.interrupt()
        _state.update { it.copy(running = false, acceptingInput = false, ok = ok) }
        publish(_state.value)
        log.info("run console finish: ok=$ok outputChars=${_state.value.output.length}")
    }

    fun dismiss() {
        synchronized(lock) { stdin = null }
        watcherActive = false
        watcher?.interrupt()
        _state.value = Snapshot()
        publish(_state.value)
    }

    private fun writeTo(stream: OutputStream, text: String): Boolean = try {
        stream.write((text + "\n").toByteArray(StandardCharsets.UTF_8))
        stream.flush()
        append("> $text")
        true
    } catch (t: Throwable) {
        append("could not send input: ${t.message ?: t::class.java.simpleName}")
        false
    }

    private fun startInputWatcher() {
        watcherActive = true
        watcher = Thread(::watchInput, "rust-run-input").apply {
            isDaemon = true
            start()
        }
    }

    private fun watchInput() {
        while (watcherActive) {
            try {
                val size = runCatching { Files.size(inputFile) }.getOrDefault(0L)
                if (size < inputOffset) inputOffset = 0
                if (size > inputOffset) {
                    val bytes = Files.readAllBytes(inputFile)
                    if (bytes.size.toLong() >= size) {
                        val fresh = bytes.copyOfRange(inputOffset.toInt(), bytes.size)
                        inputOffset = bytes.size.toLong()
                        String(fresh, StandardCharsets.UTF_8)
                            .lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach(::deliver)
                    }
                }
            } catch (t: Throwable) {
                if (watcherActive) log.warn("could not read run console input", t)
            }
            runCatching { Thread.sleep(100) }
        }
    }

    private fun deliver(text: String) {
        if (!_state.value.running) return
        val stream = synchronized(lock) { stdin.takeIf { _state.value.acceptingInput } }
        if (stream == null) {
            synchronized(pendingLock) { pending.addLast(text) }
        } else {
            writeTo(stream, text)
        }
    }

    private fun publish(snapshot: Snapshot) {
        runCatching {
            val tmp = dataDir.resolve("$STATE_FILE.tmp")
            Files.write(tmp, encode(snapshot).toByteArray(StandardCharsets.UTF_8))
            try {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure { log.warn("could not publish run console state", it) }
    }

    private fun bound(text: String): String =
        if (text.length <= MAX_CHARS) text else text.takeLast(MAX_CHARS)

    companion object {
        val KEY: ServiceKey<RustRunConsole> = ServiceKey("dev.codeassist.rust.runConsole")
        private const val MAX_CHARS = 8_000
        private const val STATE_FILE = "run-console.state"
        private const val INPUT_FILE = "run-console.input"
        private val log = Log.logger("RustConsole", RustPlugin.ID)

        /** Set by both the engine and the UI facet, which share the plugin's data directory. */
        @Volatile
        private var bridgeRoot: Path? = null

        fun configure(dir: Path) {
            bridgeRoot = dir
        }

        /** What the UI polls. Missing or malformed state is simply "nothing to show". */
        fun readSnapshot(): Snapshot {
            val root = bridgeRoot ?: return Snapshot()
            return runCatching {
                decode(String(Files.readAllBytes(root.resolve(STATE_FILE)), StandardCharsets.UTF_8))
            }.getOrDefault(Snapshot())
        }

        /** Append a line from the overlay; the build process drains it into the child's stdin. */
        fun writeInput(text: String) {
            val root = bridgeRoot ?: return
            val clean = text.replace('\r', ' ').replace('\n', ' ').trim()
            if (clean.isEmpty()) return
            runCatching {
                Files.write(
                    root.resolve(INPUT_FILE),
                    (clean + "\n").toByteArray(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                )
            }.onFailure { log.warn("could not send run console input", it) }
        }

        /** Close the panel from the UI process; a later Cargo line can still reopen it. */
        fun clearFromUi() {
            val root = bridgeRoot ?: return
            runCatching {
                Files.write(root.resolve(STATE_FILE), encode(Snapshot()).toByteArray(StandardCharsets.UTF_8))
            }.onFailure { log.warn("could not dismiss run console", it) }
        }

        private fun encode(s: Snapshot): String {
            fun b(value: String) = Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))
            return listOf(
                "format=1",
                "visible=${s.visible}",
                "title=${b(s.title)}",
                "output=${b(s.output)}",
                "running=${s.running}",
                "acceptingInput=${s.acceptingInput}",
                "ok=${s.ok?.toString() ?: "null"}",
            ).joinToString("\n", postfix = "\n")
        }

        private fun decode(text: String): Snapshot {
            val fields = text.lineSequence().mapNotNull { line ->
                val at = line.indexOf('=')
                if (at < 0) null else line.substring(0, at) to line.substring(at + 1)
            }.toMap()
            check(fields["format"] == "1") { "unknown run console state format" }
            fun b(key: String) = String(
                Base64.getDecoder().decode(fields[key].orEmpty()),
                StandardCharsets.UTF_8,
            )
            return Snapshot(
                visible = fields["visible"]?.toBoolean() ?: false,
                title = b("title"),
                output = b("output"),
                running = fields["running"]?.toBoolean() ?: false,
                acceptingInput = fields["acceptingInput"]?.toBoolean() ?: false,
                ok = when (fields["ok"]) {
                    "true" -> true
                    "false" -> false
                    else -> null
                },
            )
        }
    }
}
