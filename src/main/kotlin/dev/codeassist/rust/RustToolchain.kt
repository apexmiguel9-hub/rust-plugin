package dev.codeassist.rust

import dev.ide.platform.ServiceLookup
import dev.ide.platform.log.Logger
import dev.ide.platform.notify.ProgressHandle
import dev.ide.platform.notify.UserMessages
import dev.ide.platform.notify.USER_MESSAGES
import dev.ide.plugin.PluginRegistration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The Rust half of the toolchain and the bridge to the NDK half.
 *
 * Executables come from this plugin's `jniLibs`. Read-only files come from one named asset and are unpacked
 * into [PluginRegistration.privateDataDir] on first use. No Termux path is ever assumed.
 */
class RustToolchain(
    private val reg: PluginRegistration,
    private val log: Logger,
    private val services: ServiceLookup,
) {
    sealed interface Status {
        data class Ready(val version: String) : Status
        data class Unavailable(val reason: String) : Status
    }

    data class CommandResult(val ok: Boolean, val output: String)

    data class LinkPlan(
        val driver: Path,
        val responseFile: Path,
        val environment: Map<String, String>,
    )

    /** Native wrappers, resolved lazily: `register()` must not touch the filesystem. */
    private val nativeDir: Path? get() = reg.nativeLibraryDir
    private val cargoWrap: Path? get() = reg.nativeLibrary(CARGO_WRAPPER)
    private val rustcWrap: Path? get() = reg.nativeLibrary(RUSTC_WRAPPER)
    private val rustdocWrap: Path? get() = reg.nativeLibrary(RUSTDOC_WRAPPER)
    private val analyzer: Path? get() = reg.nativeLibrary(ANALYZER_LIB)
    private val linkerWrap: Path? get() = reg.nativeLibrary(LINKER_WRAPPER)
    private val runWrap: Path? get() = reg.nativeLibrary(RUN_WRAPPER)
    private val execHook: Path? get() = reg.nativeLibrary(EXEC_HOOK)

    /** Logical sysroot: the binary lives in the flat native dir, its std/rlibs live here. */
    private val root: Path = reg.privateDataDir.resolve("rust")
    private val cargoHome: Path = reg.privateDataDir.resolve("cargo")

    /**
     * Android exposes its trusted roots as individual PEM files under `/system/etc/security/cacerts`, but
     * bundled libcurl does not search that directory by default. Cargo then fails with "unable to get local
     * issuer certificate" before it can download any crate. Concatenate the system roots once into the
     * plugin's private storage and point both Cargo and libcurl at it. The directory also works as a CAPATH
     * because the filenames are OpenSSL hashes.
     */
    private val caBundle: Path? by lazy { buildCaBundle() }

    private fun buildCaBundle(): Path? = try {
        val systemCerts = Paths.get("/system/etc/security/cacerts")
        if (!Files.isDirectory(systemCerts)) return null
        val certs = Files.newDirectoryStream(systemCerts).use { stream ->
            stream.asSequence().filter { Files.isRegularFile(it) }
                .sortedBy { it.fileName.toString() }.toList()
        }
        if (certs.isEmpty()) return null
        val signature = certs.joinToString("|") {
            it.fileName.toString() + ":" + Files.getLastModifiedTime(it).toMillis()
        }
        val bundle = reg.privateDataDir.resolve("cacerts.pem")
        val stamp = reg.privateDataDir.resolve("cacerts.stamp")
        if (bundle.exists() && stamp.exists() && stamp.readText() == signature) return bundle
        val bytes = ByteArrayOutputStream()
        certs.forEach { bytes.write(Files.readAllBytes(it)) }
        Files.write(bundle, bytes.toByteArray())
        stamp.writeText(signature)
        bundle
    } catch (t: Throwable) {
        log.warn("could not prepare the Android CA bundle", t)
        null
    }

    val ndk: NdkToolchainBridgeAdapter by lazy {
        NdkToolchainBridgeAdapter.resolve(services.getServiceOrNull(NDK_TOOLCHAIN_KEY), log)
    }

    /** Resolved on first use, not in register(): a headless build has no UI service. */
    private val messages: UserMessages? get() = services.getServiceOrNull(USER_MESSAGES)

    @Volatile
    private var unpacked = false

    @Volatile
    private var ready: Status? = null

    @Synchronized
    fun prepare(): Status {
        if (nativeDir == null || cargoWrap == null || rustcWrap == null || analyzer == null) {
            return Status.Unavailable(
                "This plugin ships no Rust toolchain for this device's ABI (${System.getProperty("os.arch")}).",
            )
        }
        if (!unpacked) {
            val result = runCatching { unpackAssets() }
            result.exceptionOrNull()?.let {
                log.warn("could not unpack the Rust toolchain", it)
                return Status.Unavailable("The Rust toolchain could not be unpacked: ${it.message}")
            }
            unpacked = true
        }
        ready?.let { return it }
        val check = executeBlocking(listOf(rustcWrap.toString(), "--version"), root)
        return if (check.ok) {
            Status.Ready(check.output.lineSequence().firstOrNull().orEmpty()).also { ready = it }
        } else {
            Status.Unavailable("rustc did not run: ${check.output.take(200)}")
        }
    }

    /** Unpack one named archive; a classloader can open an entry but cannot list a directory. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun unpackAssets() {
        val versionStream: InputStream = javaClass.classLoader?.getResourceAsStream(ASSET_VERSION)
            ?: throw IllegalStateException("$ASSET_VERSION is not packaged in this plugin")
        val version = versionStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
            .ifEmpty { "unknown" }
        val stamp = root.resolve(".version")
        if (stamp.exists() && runCatching { stamp.readText().trim() }.getOrNull() == version) return

        val stream: InputStream = javaClass.classLoader?.getResourceAsStream(ASSET_ARCHIVE)
            ?: throw IllegalStateException("$ASSET_ARCHIVE is not packaged in this plugin")

        val progress: ProgressHandle? = messages?.startProgress("Unpacking the Rust toolchain")
        try {
            if (root.exists()) root.deleteRecursively()
            root.createDirectories()
            cargoHome.createDirectories()
            var files = 0
            ZipInputStream(stream.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val target = root.resolve(entry.name).normalize()
                    require(target.startsWith(root)) { "entry escapes the Rust sysroot: ${entry.name}" }
                    if (entry.isDirectory) {
                        target.createDirectories()
                    } else {
                        target.parent.createDirectories()
                        Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
                        files++
                        if (files % 200 == 0) progress?.detail = entry.name.substringAfterLast('/')
                    }
                    zip.closeEntry()
                }
            }
            stamp.writeText(version)
            log.info("unpacked $files Rust sysroot files into $root")
        } finally {
            progress?.finish()
        }
    }

    /** Environment every Cargo/rust-analyzer child needs. */
    fun environment(): Map<String, String> {
        val dir = nativeDir?.toString().orEmpty()
        val ndkPath = ndk.environment()[ENV_LIBRARY_PATH].orEmpty()
        val libraryPath = listOf(dir, ndkPath).filter { it.isNotBlank() }.joinToString(":")
        // rustdoc creates doctest work directories under TMPDIR. When the IDE is launched from a Termux
        // shell that variable can point at the Termux prefix, which the IDE's UID cannot see. Always give
        // children a temp directory inside the plugin's own private storage.
        val tmp = reg.privateDataDir.resolve("tmp").also { it.createDirectories() }.toString()
        return buildMap {
            put("PATH", listOf(dir, System.getenv("PATH").orEmpty()).filter { it.isNotBlank() }
                .joinToString(java.io.File.pathSeparator))
            put("TMPDIR", tmp)
            put("TEMP", tmp)
            put("TMP", tmp)
            put(ENV_LIBRARY_PATH, libraryPath)
            put("RUST_SYSROOT", root.toString())
            put("RUST_SRC_PATH", root.resolve("lib/rustlib/src/rust/library").toString())
            put("CARGO_HOME", cargoHome.toString())
            put("HOME", reg.privateDataDir.toString())
            // crates.io downloads go through bundled libcurl, which otherwise has no trusted roots on Android.
            caBundle?.let { bundle ->
                put("CARGO_HTTP_CAINFO", bundle.toString())
                put("CURL_CA_BUNDLE", bundle.toString())
                put("SSL_CERT_FILE", bundle.toString())
            }
            put("CURL_CA_PATH", "/system/etc/security/cacerts")
            put("SSL_CERT_DIR", "/system/etc/security/cacerts")
            // The wrapper inserts --sysroot and the response file env itself; these make RUSTC/CARGO
            // discoverable by build scripts that inspect them.
            rustcWrap?.let { put("RUSTC", it.toString()) }
            // Cargo invokes rustdoc for doc tests; without this it looks for a `rustdoc` binary in PATH and
            // fails with ENOENT even though the staged librustdoc.so is right beside rustc.
            rustdocWrap?.let { put("RUSTDOC", it.toString()) }
            cargoWrap?.let { put("CARGO", it.toString()) }
            // Cargo spawns build scripts from its private dataDir. SELinux allows `execute` there but denies
            // `execute_no_trans`, so a native preload shim redirects those spawns through /system/bin/linker64.
            execHook?.let { hook ->
                val previous = System.getenv("LD_PRELOAD").orEmpty()
                put("LD_PRELOAD", listOf(hook.toString(), previous).filter { it.isNotBlank() }.joinToString(" "))
            }
        }
    }

    /**
     * Cargo build scripts are host executables placed under `target/debug/build/.../out`. The project lives
     * on FUSE, which forbids exec mappings, so `target/` must be on the plugin's private (executable)
     * filesystem. Only the final `.so` is copied back to the project's jniLibs for APK packaging.
     */
    fun targetDir(moduleName: String): Path =
        reg.privateDataDir.resolve("target").resolve(moduleName).also { it.createDirectories() }

    fun cargoCommand(vararg args: String): List<String>? =
        cargoWrap?.let { listOf(it.toString()) + args }

    fun rustcCommand(vararg args: String): List<String>? =
        rustcWrap?.let { listOf(it.toString()) + args }

    /**
     * Recent rust-analyzer builds speak LSP over stdio by default and reject `--stdio` with
     * "unexpected flag: --stdio". The staged binary is one of those, so start it with no arguments.
     */
    fun analyzerCommand(): List<String>? =
        analyzer?.let { listOf(it.toString()) }

    /**
     * Build the linker response file from the NDK service. Returns null when no usable clang is reachable;
     * callers then disable linking while leaving `cargo check` alone.
     */
    fun linkPlan(facet: RustFacet): LinkPlan? {
        val wrapper = linkerWrap ?: return null
        if (!ndk.available) return null
        val prepared = ndk.prepare()
        if (!prepared.ready) {
            log.info("Rust link disabled: ${prepared.reason}")
            return null
        }
        val driver = ndk.driver() ?: return null
        val abi = abiForRustTarget(facet.target) ?: return null
        // Rust already passes `-shared` itself for cdylib/dylib crates. Adding it here would also apply to
        // host build scripts (on Android host and target are the same triple), producing ET_DYN files with
        // no interpreter that Cargo cannot execute. The response file must stay mode-neutral.
        val flags = ndk.linkFlags(abi, false)
        if (flags.isEmpty()) return null

        val response = root.resolve("link-${abi}.rsp")
        response.parent.createDirectories()
        response.writeText(flags.joinToString("\n") + "\n", StandardCharsets.UTF_8)

        val env = buildMap {
            putAll(environment())
            put("RUST_NDK_DRIVER", driver.toString())
            put("RUST_LINK_RSP", response.toString())
            ndk.libraryDir()?.let { put("RUST_NDK_LIBDIR", it.toString()) }
            // Rust std for Android is C++-linked, so use g++ driver mode for every target link.
            put("RUST_LINK_CXX", "1")
            ndk.targetFor(facet.target)?.let { put("RUST_TARGET", it) }
        }
        return LinkPlan(driver, response, env)
    }

    /** Writes Cargo's per-module target config. Called only when a link plan exists. */
    fun writeCargoConfig(moduleDir: Path, plan: LinkPlan, target: String): Path {
        val config = moduleDir.resolve(".cargo/config.toml")
        config.parent.createDirectories()
        val linker = linkerWrap?.toString().orEmpty()
        val passthrough = listOf(
            "RUST_NDK_DRIVER", "RUST_LINK_RSP", "RUST_NDK_LIBDIR", "RUST_LINK_CXX", "RUST_TARGET",
            "RUST_RUN_LINKER", "CARGO_HTTP_CAINFO", "CURL_CA_BUNDLE", "CURL_CA_PATH", "SSL_CERT_FILE",
            "SSL_CERT_DIR", "LD_PRELOAD",
        )
        config.writeText(
            buildString {
                appendLine("# Generated by CodeAssist Rust. Do not edit; the plugin rewrites it.")
                appendLine("[target.$target]")
                appendLine("linker = ${toml(linker)}")
                // Cargo uses `runner` only for `run` and test binaries. Android 10+ forbids execve() of a
                // file the app wrote, so the runner loads it through the platform linker instead.
                runWrap?.let { appendLine("runner = ${toml(it.toString())}") }
                appendLine()
                appendLine("[env]")
                passthrough.forEach { key ->
                    plan.environment[key]?.let { appendLine("$key = ${toml(it)}") }
                }
                // The project lives on FUSE (no exec mappings). The runner stages the binary into the
                // plugin's private internal storage first, which is a normal filesystem.
                runWrap?.let {
                    val runDir = reg.privateDataDir.resolve("run")
                    runDir.createDirectories()
                    appendLine("RUST_RUN_DIR = ${toml(runDir.toString())}")
                }
            },
            StandardCharsets.UTF_8,
        )
        return config
    }

    /** TOML basic string: backslash and quote are the only escapes a path can need on Android. */
    private fun toml(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** Blocking version probe used by [prepare]; short-lived, so no cancellation wiring is needed. */
    private fun executeBlocking(command: List<String>, workingDir: Path): CommandResult = try {
        val builder = ProcessBuilder(command)
            .directory(workingDir.toFile())
            .redirectErrorStream(true)
        // The wrappers need RUST_SYSROOT and the loader path even for `--version`.
        environment().forEach { (key, value) -> builder.environment()[key] = value }
        val process = builder.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        val exit = process.waitFor()
        CommandResult(exit == 0, output.trim())
    } catch (t: Throwable) {
        log.warn("could not run ${command.firstOrNull()}", t)
        CommandResult(false, t.message ?: t.toString())
    }

    /**
     * Cargo execution with cooperative cancellation and a watchdog. Output is drained on a separate thread:
     * reading only after `waitFor` deadlocks as soon as diagnostics fill the pipe.
     */
    suspend fun execute(
        command: List<String>,
        workingDir: Path,
        extraEnv: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 900,
        checkCanceled: () -> Unit,
        onLine: (String) -> Unit = {},
        console: RustRunConsole? = null,
    ): CommandResult {
        if (workingDir.toFile().exists().not()) {
            return CommandResult(false, "working directory does not exist: $workingDir")
        }
        var stdin: java.io.OutputStream? = null
        var process: Process? = null
        return try {
            val builder = ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectErrorStream(true)
            (environment() + extraEnv).forEach { (key, value) -> builder.environment()[key] = value }
            val started = builder.start()
            process = started
            stdin = started.outputStream
            if (console != null) console.attachStdin(stdin!!) else stdin!!.close()

            val collected = StringBuilder()
            val reader = Thread {
                try {
                    started.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            synchronized(collected) { collected.appendLine(line) }
                            onLine(line)
                        }
                    }
                } catch (_: Throwable) {
                    // A killed process closes the stream; that is expected on cancel or timeout.
                }
            }.apply { isDaemon = true; start() }

            val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
            var timedOut = false
            while (started.isAlive) {
                checkCanceled()
                if (System.currentTimeMillis() > deadline) {
                    timedOut = true
                    started.destroyForcibly()
                    break
                }
                delay(50)
            }
            reader.join(1_000)
            val output = synchronized(collected) { collected.toString() }
            val exit = runCatching { started.exitValue() }.getOrDefault(-1)
            when {
                timedOut -> CommandResult(false, "timed out after ${timeoutSeconds}s\n$output")
                else -> CommandResult(exit == 0, output)
            }
        } catch (c: CancellationException) {
            // Stop must kill Cargo *and* the program it launched, or the child keeps holding the terminal
            // host's "running" state and the next Run meets the "Ya en ejecución" dialog forever.
            process?.destroyForcibly()
            throw c
        } catch (t: Throwable) {
            log.warn("could not run ${command.firstOrNull()}", t)
            CommandResult(false, t.message ?: t.toString())
        } finally {
            console?.detachStdin()
            stdin?.let { runCatching { it.close() } }
        }
    }

    private fun abiForRustTarget(target: String): String? = when (target) {
        "aarch64-linux-android" -> "arm64-v8a"
        "armv7-linux-androideabi" -> "armeabi-v7a"
        "i686-linux-android" -> "x86"
        "x86_64-linux-android" -> "x86_64"
        else -> null
    }

    private fun NdkToolchainBridgeAdapter.targetFor(rustTarget: String): String? =
        when (rustTarget) {
            "aarch64-linux-android" -> clangTarget("arm64-v8a")
            "armv7-linux-androideabi" -> clangTarget("armeabi-v7a")
            "i686-linux-android" -> clangTarget("x86")
            "x86_64-linux-android" -> clangTarget("x86_64")
            else -> null
        }.orEmpty().ifBlank { null }

    companion object {
        const val RUSTC_WRAPPER = "rustcwrap"
        const val RUSTDOC_WRAPPER = "rustdocwrap"
        const val CARGO_WRAPPER = "cargowrap"
        const val ANALYZER_LIB = "rust_analyzer"
        const val LINKER_WRAPPER = "rustlinker"
        const val RUN_WRAPPER = "rustrun2"
        const val EXEC_HOOK = "exec_hook"
        const val ASSET_ARCHIVE = "assets/rust-toolchain.zip"
        const val ASSET_VERSION = "assets/rust-toolchain.version"
        const val ENV_LIBRARY_PATH = "LD_LIBRARY_PATH"
    }
}
