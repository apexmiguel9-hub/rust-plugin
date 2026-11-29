package dev.codeassist.rust

import dev.ide.build.AlwaysRun
import dev.ide.build.BuildConfiguration
import dev.ide.build.BuildContext
import dev.ide.build.RunAction
import dev.ide.build.RunTaskProvider
import dev.ide.build.RunTaskSpec
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskGraph
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.Module
import dev.ide.platform.log.Logger
import kotlinx.coroutines.CancellationException
import java.nio.file.Paths

/** Run entries for Cargo programs: run, test and a plain check that never needs a linker plan. */
class RustRunTaskProvider(
    private val toolchain: () -> RustToolchain?,
    private val log: Logger,
    private val console: RustRunConsole,
) : RunTaskProvider {

    override fun tasksFor(module: Module): List<RunTaskSpec> {
        val facet = module.facets.get(RUST_FACET_KEY) ?: return emptyList()
        val items = mutableListOf(
            RunTaskSpec("rust:check:${module.name}", "Rust: cargo check (${module.name})", "build"),
        )
        if (facet.crateType == CrateType.BIN) {
            items += RunTaskSpec("rust:run:${module.name}", "Rust: cargo run (${module.name})", "run")
        }
        items += RunTaskSpec("rust:test:${module.name}", "Rust: cargo test (${module.name})", "test")
        return items
    }

    override fun actionFor(spec: RunTaskSpec, project: dev.ide.model.Project, module: Module, ctx: BuildContext): RunAction? {
        val facet = module.facets.get(RUST_FACET_KEY) ?: return null
        val mode = when {
            spec.id.startsWith("rust:check:") -> RustRunMode.CHECK
            spec.id.startsWith("rust:run:") -> RustRunMode.RUN
            spec.id.startsWith("rust:test:") -> RustRunMode.TEST
            else -> return null
        }
        val taskName = TaskName(":${module.name}:${spec.id.replace(':', '_')}")
        val task = RustRunTask(taskName, module, facet, mode, toolchain, log, console)
        return RunAction(
            header = spec.label,
            graph = SingleTaskGraph(task),
            banner = "Rust ${mode.name.lowercase()} — ${module.name}",
        )
    }
}

enum class RustRunMode { CHECK, RUN, TEST }

internal class RustRunTask(
    override val name: TaskName,
    private val module: Module,
    private val facet: RustFacet,
    private val mode: RustRunMode,
    private val toolchain: () -> RustToolchain?,
    private val log: Logger,
    private val console: RustRunConsole,
) : Task, AlwaysRun {
    // A Run/test action is an event, not a build artifact. Without AlwaysRun the host's fingerprint cache
    // marks the second identical invocation UP-TO-DATE, so the floating console never opens again.

    private val moduleDir get() = Paths.get(module.dir.path)

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            property("facet", RustFacetCodec.encode(facet).toString())
            property("mode", mode.name)
        }

    override val outputs: TaskOutputs get() = TaskOutputsImpl()

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val tools = toolchain() ?: return TaskResult.Failed("no Rust toolchain in this plugin")
        val prepared = tools.prepare()
        if (prepared is RustToolchain.Status.Unavailable) return TaskResult.Failed(prepared.reason)

        val args = buildList {
            when (mode) {
                RustRunMode.CHECK -> add("check")
                RustRunMode.RUN -> add("run")
                RustRunMode.TEST -> add("test")
            }
            add("--target")
            add(facet.target)
            if (facet.profile == "release" && mode != RustRunMode.CHECK) add("--release")
            if (facet.features.isNotEmpty()) {
                add("--features")
                add(facet.features.joinToString(","))
            }
            addAll(facet.cargoArgs)
        }
        val command = tools.cargoCommand(*args.toTypedArray())
            ?: return TaskResult.Failed("cargo wrapper is missing from this plugin")

        val env = mutableMapOf<String, String>(
            "CARGO_TARGET_DIR" to moduleDir.resolve("build/rust/target").toString(),
            // The NDK toolchain carries a DT_RPATH that Android's linker reports on every link. Rust then
            // surfaces that stderr as `#[warn(linker_messages)]`; neither says anything about the user's code.
            "RUSTFLAGS" to (listOf("-A linker_messages") + facet.rustflags).joinToString(" "),
        )
        if (mode != RustRunMode.CHECK) {
            // `cargo test` links a test *harness executable* even for a cdylib crate. The shared response file
            // carries `-shared`, so using it here produced an SO with no entry point and the harness died with
            // SIGSEGV before printing a single test. Link tests with the executable response file instead.
            val linkFacet = if (mode == RustRunMode.TEST) facet.copy(crateType = CrateType.BIN) else facet
            val plan = tools.linkPlan(linkFacet)
                ?: return TaskResult.Failed(
                    "Rust ${mode.name.lowercase()} needs the NDK plugin's clang service " +
                        "(dev.codeassist.ndk 1.5.0+).",
                )
            tools.writeCargoConfig(moduleDir, plan, facet.target)
            plan.environment.forEach { (key, value) -> env[key] = value }
        }

        // `check` stays in the normal build console; `run`/`test` also get the floating panel because their
        // output is what the user actually wants to read and, for interactive programs, write into.
        val floating = mode != RustRunMode.CHECK
        if (floating) {
            console.begin("Rust ${mode.name.lowercase()} — ${module.name}", acceptsInput = true)
        }
        val result = try {
            tools.execute(
                command,
                moduleDir,
                env,
                checkCanceled = { ctx.checkCanceled() },
                onLine = { line ->
                    if (line.isNotBlank() && !isToolchainNoise(line)) {
                        ctx.logger()(line)
                        if (floating) console.append(line)
                    }
                },
                console = if (floating) console else null,
            )
        } catch (c: CancellationException) {
            if (floating) console.dismiss()
            throw c
        }
        if (floating) console.finish(result.ok)
        ctx.logger()("rust: cargo ${mode.name.lowercase()} exited ${if (result.ok) "0" else "non-zero"}")
        return if (result.ok) TaskResult.Success else TaskResult.Failed(result.output.take(300))
    }
}

/** Android's loader complains about the toolchain's legacy DT_RPATH on every exec; it is not user output. */
private fun isToolchainNoise(line: String): Boolean =
    line.contains("WARNING: linker: Warning:") || line.contains("unused DT entry: DT_RPATH")

internal class SingleTaskGraph(private val task: Task) : TaskGraph {
    override val tasks: List<Task> = listOf(task)
    override fun dependencies(t: Task): List<Task> = emptyList()
    override fun topologicalLevels(): List<List<Task>> = listOf(tasks)
}
