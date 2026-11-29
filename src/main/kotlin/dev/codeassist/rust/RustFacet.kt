package dev.codeassist.rust

import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.Facet
import dev.ide.model.FacetCodec
import dev.ide.model.FacetKey
import dev.ide.model.FacetTemplate
import dev.ide.model.ModuleType
import dev.ide.model.PlatformKind
import dev.ide.model.SourceSetTemplate

val RUST_FACET_KEY = FacetKey<RustFacet>("rust")
val RUST_CONTENT = ContentRole("rust-source")
val RUST_PLATFORM = PlatformKind("RUST")

enum class CrateType { BIN, LIB, CDYLIB }

data class RustFacet(
    val crateType: CrateType = CrateType.BIN,
    val profile: String = "dev",
    val features: List<String> = emptyList(),
    val rustflags: List<String> = emptyList(),
    val target: String = "aarch64-linux-android",
    /** Name of the resulting `lib<name>.so`, for cdylib modules folded into an APK. */
    val androidLibName: String? = null,
    val cargoArgs: List<String> = emptyList(),
) : Facet {
    override val key: FacetKey<*> get() = RUST_FACET_KEY
}

object RustFacetCodec : FacetCodec<RustFacet> {
    override val key: FacetKey<RustFacet> = RUST_FACET_KEY
    override val tomlTable: String = "rust"

    override fun encode(facet: RustFacet): Map<String, Any?> = buildMap {
        put("crateType", facet.crateType.name)
        put("profile", facet.profile)
        if (facet.features.isNotEmpty()) put("features", facet.features)
        if (facet.rustflags.isNotEmpty()) put("rustflags", facet.rustflags)
        put("target", facet.target)
        // An unset field is absent, never null: module.toml cannot represent null facet values.
        facet.androidLibName?.let { put("androidLibName", it) }
        if (facet.cargoArgs.isNotEmpty()) put("cargoArgs", facet.cargoArgs)
    }

    override fun decode(values: Map<String, Any?>): RustFacet = RustFacet(
        crateType = runCatching { CrateType.valueOf(values["crateType"]?.toString() ?: "BIN") }
            .getOrDefault(CrateType.BIN),
        profile = values["profile"]?.toString() ?: "dev",
        features = strings(values["features"]),
        rustflags = strings(values["rustflags"]),
        target = values["target"]?.toString() ?: "aarch64-linux-android",
        androidLibName = values["androidLibName"]?.toString(),
        cargoArgs = strings(values["cargoArgs"]),
    )

    private fun strings(value: Any?): List<String> =
        (value as? List<*>)?.filterIsInstance<String>() ?: emptyList()
}

/** A module whose sources are a Cargo package, whether it ends in a program or a shared library. */
open class RustModuleType : ModuleType {
    override val id: String = "rust-lib"
    override val displayName: String = "Rust library"
    override val platform: PlatformKind = RUST_PLATFORM

    override fun defaultSourceSets(): List<SourceSetTemplate> = listOf(
        SourceSetTemplate(
            "main",
            DependencyScope.IMPLEMENTATION,
            mapOf("src" to setOf(RUST_CONTENT)),
        ),
    )

    override fun defaultFacets(): List<FacetTemplate> = listOf(
        FacetTemplate(
            RUST_FACET_KEY,
            mapOf(
                "crateType" to "LIB",
                "profile" to "dev",
                "target" to "aarch64-linux-android",
            ),
        ),
    )

    override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)
}

class RustAppModuleType : RustModuleType() {
    override val id: String = "rust-app"
    override val displayName: String = "Rust application"
    override fun defaultFacets(): List<FacetTemplate> = listOf(
        FacetTemplate(
            RUST_FACET_KEY,
            mapOf(
                "crateType" to "BIN",
                "profile" to "dev",
                "target" to "aarch64-linux-android",
            ),
        ),
    )
}
