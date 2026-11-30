package dev.codeassist.rust

import dev.ide.build.BuildConfiguration
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildGoal
import dev.ide.build.BuildPlugin
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticLocation
import dev.ide.build.Lifecycle
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.Module
import dev.ide.platform.log.Logger
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.stream.Collectors
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.writeText

/** Adds Cargo check/build tasks to modules carrying a [RustFacet] and folds cdylibs into the APK. */
class RustBuildPlugin(
    private val toolchain: () -> RustToolchain?,
    private val log: Logger,
) : BuildPlugin {
    override val id: String = "rust"

    override fun appliesTo(config: BuildConfiguration): Boolean =
        config.request.goal != BuildGoal.CLEAN &&
            config.project.modules.any { it.facets.get(RUST_FACET_KEY) != null }

    override fun apply(config: BuildConfiguration) {
        val variant = config.request.variant.name
        for (module in config.project.modules) {
            val facet = module.facets.get(RUST_FACET_KEY) ?: continue
            val buildDir = config.env.buildDir(module).resolve("rust")
            // Host build scripts need an executable filesystem; project directories are FUSE/noexec.
            val targetDir = toolchain()?.targetDir(module.name) ?: buildDir.resolve("target")
            val moduleDir = Paths.get(module.dir.path)

            val checkName = TaskName(":${module.name}:rustCheck")
            val buildName = TaskName(":${module.name}:rustBuild")

            config.tasks.register(checkName) {
                RustCargoTask(
                    name = checkName,
                    module = module,
                    facet = facet,
                    buildDir = buildDir,
                    targetDir = targetDir,
                    toolchain = toolchain,
                    log = log,
                    checkOnly = true,
                )
            }
            config.tasks.register(buildName) {
                RustCargoTask(
                    name = buildName,
                    module = module,
                    facet = facet,
                    buildDir = buildDir,
                    targetDir = targetDir,
                    toolchain = toolchain,
                    log = log,
                    checkOnly = false,
                )
            }

            // Declare the generated jniLibs to the host. Older hosts package only the module's own roots, so
            // the task then writes into src/main/jniLibs as well (see RustCargoTask.nativeDirs).
            val declared = try {
                val dir = buildDir.resolve("jniLibs")
                config.addNativeLibraries(module, dir, buildName)
                true
            } catch (_: LinkageError) {
                log.info("this IDE cannot package build-directory native libraries; Rust also writes src/main/jniLibs")
                false
            }
            RustState.nativeDirs = RustState.nativeDirs + (module.name to if (declared) {
                listOf(buildDir.resolve("jniLibs"))
            } else {
                listOf(
                    buildDir.resolve("jniLibs"),
                    moduleDir.resolve("src/main/jniLibs"),
                )
            })

            config.tasks.named(TaskName(":${module.name}:mergeNativeLibs${variant.replaceFirstChar { it.uppercase() }}"))
                .configure { dependsOn(buildName) }
            config.tasks.named(Lifecycle.assemble(module.name)).configure { dependsOn(buildName) }
            config.tasks.named(Lifecycle.assemble(module.name, variant)).configure { dependsOn(buildName) }
        }
    }
}

internal class RustCargoTask(
    override val name: TaskName,
    private val module: Module,
    private val facet: RustFacet,
    private val buildDir: Path,
    private val targetDir: Path,
    private val toolchain: () -> RustToolchain?,
    private val log: Logger,
    private val checkOnly: Boolean,
) : Task {

    private val moduleDir: Path get() = Paths.get(module.dir.path)
    private val abi: String get() = when (facet.target) {
        "aarch64-linux-android" -> "arm64-v8a"
        "armv7-linux-androideabi" -> "armeabi-v7a"
        "i686-linux-android" -> "x86"
        "x86_64-linux-android" -> "x86_64"
        else -> "unknown"
    }

    private fun sources(): List<Path> {
        val root = moduleDir.resolve("src")
        if (!Files.isDirectory(root)) return emptyList()
        return Files.walk(root).use { walk ->
            walk.filter { Files.isRegularFile(it) && it.extension == "rs" }
                .collect(Collectors.toList())
        }.sorted()
    }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            sources().forEach { property("src:$it", runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0)) }
            listOf("Cargo.toml", "Cargo.lock", ".cargo/config.toml").forEach { name ->
                val file = moduleDir.resolve(name)
                property("file:$name", if (Files.exists(file)) runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0) else -1)
            }
            property("facet", RustFacetCodec.encode(facet).toString())
            property("checkOnly", checkOnly)
            // A new toolchain or a new NDK bridge changes the result even when no source did.
            property("toolchain", toolchain()?.let { statusOf(it).toString() } ?: "missing")
        }

    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath("target", targetDir)
            if (!checkOnly) dirPath("jni", buildDir.resolve("jniLibs"))
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val tools = toolchain() ?: return TaskResult.Failed("no Rust toolchain in this plugin")
        val prepared = tools.prepare()
        if (prepared is RustToolchain.Status.Unavailable) return TaskResult.Failed(prepared.reason)
        ctx.logger()("rust: ${(prepared as RustToolchain.Status.Ready).version}")

        val args = mutableListOf<String>()
        if (checkOnly) {
            args += listOf("check", "--message-format=json")
        } else {
            args += listOf("build", "--target", facet.target, "--message-format=json")
            if (facet.profile == "release") args += "--release"
            when (facet.crateType) {
                CrateType.BIN -> Unit
                CrateType.LIB, CrateType.CDYLIB -> args += "--lib"
            }
        }
        if (facet.features.isNotEmpty()) args += listOf("--features", facet.features.joinToString(","))
        args += facet.cargoArgs

        val command = tools.cargoCommand(*args.toTypedArray())
            ?: return TaskResult.Failed("cargo wrapper is missing from this plugin")

        val extraEnv = mutableMapOf<String, String>(
            "CARGO_TARGET_DIR" to targetDir.toString(),
            "RUSTFLAGS" to facet.rustflags.joinToString(" "),
        )
        if (!checkOnly) {
            val plan = tools.linkPlan(facet)
                ?: return TaskResult.Failed(
                    "Rust linking needs the NDK plugin's clang service. Install/update the NDK plugin " +
                        "(dev.codeassist.ndk 1.5.0+). `cargo check` does not link.",
                )
            tools.writeCargoConfig(moduleDir, plan, facet.target)
            plan.environment.forEach { (key, value) -> extraEnv[key] = value }
        }

        ctx.logger()("rust: ${command.joinToString(" ")}")
        val result = tools.execute(
            command = command,
            workingDir = moduleDir,
            extraEnv = extraEnv,
            checkCanceled = { ctx.checkCanceled() },
        )
        val logFile = buildDir.resolve(if (checkOnly) "cargo-check.jsonl" else "cargo-build.jsonl")
        logFile.parent.createDirectories()
        logFile.writeText(result.output, StandardCharsets.UTF_8)
        reportDiagnostics(ctx, result.output)

        if (!result.ok) {
            ctx.logger()("rust: cargo failed; see ${logFile}")
            return TaskResult.Failed(result.output.lineSequence().lastOrNull()?.take(300) ?: "cargo failed")
        }
        if (!checkOnly) copyOutputs(ctx)
        return TaskResult.Success
    }

    private fun copyOutputs(ctx: TaskContext) {
        val profile = if (facet.profile == "release") "release" else "debug"
        val from = targetDir.resolve(facet.target).resolve(profile)
        if (!Files.isDirectory(from)) return
        val jniDirs = RustState.nativeDirs[module.name].orEmpty()
        val abiDirs = jniDirs.map { it.resolve(abi) }
        abiDirs.forEach { Files.createDirectories(it) }

        Files.walk(from).use { walk ->
            walk.filter { Files.isRegularFile(it) && it.extension == "so" }
                .collect(Collectors.toList())
        }.forEach { so ->
            abiDirs.forEach { dir ->
                Files.copy(so, dir.resolve(so.fileName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        if (facet.crateType == CrateType.BIN) {
            val binDir = buildDir.resolve("bin").also { Files.createDirectories(it) }
            Files.walk(from).use { walk ->
                walk.filter { Files.isRegularFile(it) && it.toFile().canExecute() && it.extension != "so" }
                    .collect(Collectors.toList())
            }.take(20).forEach { bin ->
                Files.copy(bin, binDir.resolve(bin.fileName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                binDir.resolve(bin.fileName).toFile().setExecutable(true, false)
            }
        }
        ctx.logger()("rust: packaged outputs from ${from}")
    }

    private fun reportDiagnostics(ctx: TaskContext, output: String) {
        CargoOutput.parse(output).take(500).forEach { diagnostic ->
            val severity = when (diagnostic.level) {
                "warning" -> BuildSeverity.WARNING
                "error" -> BuildSeverity.ERROR
                else -> BuildSeverity.INFO
            }
            val path = diagnostic.file?.let { name ->
                val file = java.nio.file.Paths.get(name)
                (if (file.isAbsolute) file else moduleDir.resolve(file)).toString()
            } ?: module.dir.path
            ctx.diagnostics.report(
                BuildDiagnostic(
                    severity = severity,
                    message = diagnostic.message,
                    source = "rustc",
                    location = DiagnosticLocation(
                        path = path,
                        line = diagnostic.line ?: -1,
                        column = diagnostic.column ?: -1,
                    ),
                    kind = dev.ide.build.DiagnosticKind.COMPILER,
                ),
            )
        }
    }

    private fun statusOf(tools: RustToolchain): Any = when (val s = tools.prepare()) {
        is RustToolchain.Status.Ready -> s.version
        is RustToolchain.Status.Unavailable -> s.reason
    }

    private companion object {
        // Keep the compile-time facet key in this file's imports; a missing facet must never silently build.
        val FACET_KEY = RUST_FACET_KEY
    }
}
