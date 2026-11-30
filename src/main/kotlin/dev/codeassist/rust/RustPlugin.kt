package dev.codeassist.rust

import dev.ide.build.BUILD_PLUGIN_EP
import dev.ide.build.RUN_TASK_PROVIDER_EP
import dev.ide.lang.FILE_TYPE_EP
import dev.ide.lang.FileTypeMapping
import dev.ide.lang.LanguageId
import dev.ide.model.FACET_CODEC_EP
import dev.ide.model.ModuleTypeExtensionPoint
import dev.ide.model.template.ProjectTemplateExtensionPoint
import dev.ide.platform.ServiceLookup
import dev.ide.platform.ServiceScopeLevel
import dev.ide.platform.log.Log
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.action.ActionPlaces
import dev.ide.plugin.action.SimpleAction

/** The engine facet: everything that does not need Compose. */
class RustPlugin : Plugin {
    companion object {
        const val ID: String = "dev.codeassist.rust"
        const val RUST_LANGUAGE: String = "rust"
        const val SUFFIX: String = ".rs"
    }

    private var services: ServiceLookup = ServiceLookup.Empty
    private val log = Log.logger("Rust", ID)

    override fun register(reg: PluginRegistration) {
        services = reg.appServices
        // Published once for both tiers: Cargo runs in the build process and the overlay in the main one, so
        // both resolve the same on-disk transcript under this shared data directory.
        RustRunConsole.configure(reg.dataDir)
        reg.service(RustRunConsole.KEY, ServiceScopeLevel.APPLICATION) { RustRunConsole(reg.dataDir) }
        val runConsole = services.getService(RustRunConsole.KEY)
        val toolchain = RustToolchain(reg = reg, log = log, services = services)

        // Routing and language intelligence. The host turns LSP publishDiagnostics into editor markers;
        // no separate DiagnosticProvider is registered for a language with a server.
        reg.register(FILE_TYPE_EP, FileTypeMapping(listOf(SUFFIX), LanguageId(RUST_LANGUAGE)))
        reg.registerRustLanguageServer(toolchain)

        // Project model: a Cargo package is a module with a Rust facet, not a Gradle/Android module.
        reg.register(FACET_CODEC_EP, RustFacetCodec)
        reg.register(ModuleTypeExtensionPoint, RustModuleType())
        reg.register(ModuleTypeExtensionPoint, RustAppModuleType())
        reg.register(ProjectTemplateExtensionPoint, RustConsoleTemplate())
        reg.register(ProjectTemplateExtensionPoint, RustJniTemplate())
        reg.register(ProjectTemplateExtensionPoint, RustNativeAppTemplate())
        if (RustState.SLINT_TEMPLATE_ENABLED) {
            reg.register(ProjectTemplateExtensionPoint, RustSlintTemplate())
        }

        // Build and Run. Both receive the toolchain by supplier so no filesystem work happens in register().
        reg.register(BUILD_PLUGIN_EP, RustBuildPlugin({ toolchain }, log))
        reg.register(RUN_TASK_PROVIDER_EP, RustRunTaskProvider({ toolchain }, log, runConsole))

        reg.register(
            dev.ide.plugin.action.UI_ACTION_EP,
            SimpleAction(
                id = "$ID.toolchainStatus",
                text = "Rust: toolchain status",
                places = setOf(ActionPlaces.COMMAND_PALETTE, ActionPlaces.MORE_MENU),
                iconId = "code",
            ) { _ ->
                val state = when (val status = toolchain.prepare()) {
                    is RustToolchain.Status.Ready -> {
                        val ndk = toolchain.ndk
                        val linking = if (ndk.available && ndk.prepare().ready) {
                            "linking via ${ndk.driver()?.fileName ?: "NDK clang"}"
                        } else {
                            "linking unavailable; cargo check still works"
                        }
                        "${status.version} — $linking"
                    }
                    is RustToolchain.Status.Unavailable -> status.reason
                }
                dev.ide.plugin.action.ActionResult.message(state)
            },
        )
    }

    override fun dispose() {
        RustState.nativeDirs = emptyMap()
        RustLanguageServerDefinition.toolchain = null
    }
}
