package dev.codeassist.rust

import dev.ide.lang.LanguageId
import dev.ide.lsp.LANGUAGE_SERVER_EP
import dev.ide.lsp.LanguageServerConnection
import dev.ide.lsp.LanguageServerContext
import dev.ide.lsp.LanguageServerDefinition
import dev.ide.plugin.PluginRegistration
import java.nio.file.Files
import java.nio.file.Path

/** rust-analyzer, started as an LSP over stdio with the staged toolchain on its environment. */
object RustLanguageServerDefinition : LanguageServerDefinition {
    override val id: String = "rust-analyzer"
    override val displayName: String = "rust-analyzer"
    override val languages: Set<LanguageId> = setOf(LanguageId(RustPlugin.RUST_LANGUAGE))

    @Volatile
    var toolchain: RustToolchain? = null

    override fun start(context: LanguageServerContext): LanguageServerConnection? {
        val toolchain = toolchain ?: return null
        val status = toolchain.prepare()
        if (status is RustToolchain.Status.Unavailable) {
            context.logger.warn("rust-analyzer unavailable: ${status.reason}")
            return null
        }
        val command = toolchain.analyzerCommand() ?: return null
        return LanguageServerConnection.process(
            command = command,
            workingDirectory = context.root,
            environment = toolchain.environment(),
        )
    }

    /** Cargo package root: the nearest ancestor with a Cargo.toml, not the IDE workspace root. */
    override fun rootFor(file: Path, context: LanguageServerContext): Path? {
        var dir: Path? = file.parent
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("Cargo.toml"))) return dir
            if (dir == context.root || dir == context.projectRoot) break
            dir = dir.parent
        }
        return null
    }
}

fun PluginRegistration.registerRustLanguageServer(toolchain: RustToolchain) {
    RustLanguageServerDefinition.toolchain = toolchain
    register(LANGUAGE_SERVER_EP, RustLanguageServerDefinition)
}
