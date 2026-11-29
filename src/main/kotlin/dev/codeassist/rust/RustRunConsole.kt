package dev.codeassist.rust

import dev.ide.platform.ServiceKey
import dev.ide.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.OutputStream

/**
 * One floating Run console per plugin instance.
 *
 * The engine facet owns the Cargo process; the UI facet only renders this state. It is registered as an
 * APPLICATION-scoped service so both halves resolve the same instance through the IDE's container rather
 * than through a static, and it dies with the plugin.
 */
class RustRunConsole {

    data class Snapshot(
        val visible: Boolean = false,
        val title: String = "",
        val output: String = "",
        val running: Boolean = false,
        val acceptingInput: Boolean = false,
        val ok: Boolean? = null,
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    private val lock = Any()
    private var stdin: OutputStream? = null

    /** Begin a session. Input is only useful for `run`/`test`, never for a plain `check`. */
    fun begin(title: String, acceptsInput: Boolean) {
        synchronized(lock) { stdin = null }
        _state.value = Snapshot(visible = true, title = title, running = true, acceptingInput = false)
        if (acceptsInput) _state.update { it.copy(acceptingInput = true) }
        log.info("run console begin: $title (input=$acceptsInput)")
    }

    /** Called from Cargo's stdout drain thread, so it must stay cheap and thread-safe. */
    fun append(line: String) {
        if (line.isEmpty()) return
        _state.update { state ->
            if (!state.visible) state else state.copy(output = bound(state.output + line + "\n"))
        }
    }

    /** Attach the live process stdin while Cargo (and the child it runs) is alive. */
    fun attachStdin(stream: OutputStream) {
        synchronized(lock) { stdin = stream }
        _state.update { it.copy(acceptingInput = true) }
    }

    fun detachStdin() {
        synchronized(lock) { stdin = null }
        _state.update { it.copy(acceptingInput = false) }
    }

    /** Send a line to the running program, echoing it into the transcript. */
    fun sendInput(text: String): Boolean {
        if (text.isEmpty()) return false
        val stream = synchronized(lock) { stdin.takeIf { _state.value.acceptingInput } }
        if (stream == null) {
            append("(input is no longer available)")
            return false
        }
        return try {
            stream.write((text + "\n").toByteArray(Charsets.UTF_8))
            stream.flush()
            append("> $text")
            true
        } catch (t: Throwable) {
            append("could not send input: ${t.message ?: t::class.java.simpleName}")
            false
        }
    }

    fun finish(ok: Boolean) {
        synchronized(lock) { stdin = null }
        _state.update { it.copy(running = false, acceptingInput = false, ok = ok) }
        log.info("run console finish: ok=$ok outputChars=${_state.value.output.length}")
    }

    fun dismiss() {
        synchronized(lock) { stdin = null }
        _state.value = Snapshot()
    }

    private fun bound(text: String): String =
        if (text.length <= MAX_CHARS) text else text.takeLast(MAX_CHARS)

    companion object {
        val KEY: ServiceKey<RustRunConsole> = ServiceKey("dev.codeassist.rust.runConsole")
        private const val MAX_CHARS = 8_000
        private val log = Log.logger("RustConsole", RustPlugin.ID)
    }
}

/**
 * Same-instance fallback for the UI facet.
 *
 * The host normally hands the overlay the console through `UiContext.service`. Keeping one volatile reference
 * here too means a host whose UI service lookup resolves against a different container still renders the
 * transcript the engine actually wrote, instead of silently drawing nothing.
 */
object RustUiBridge {
    @Volatile
    var console: RustRunConsole? = null
}
