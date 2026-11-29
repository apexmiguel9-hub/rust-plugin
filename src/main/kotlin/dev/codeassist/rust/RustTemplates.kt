package dev.codeassist.rust

import dev.ide.model.BuildSystemId
import dev.ide.model.FacetData
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter

internal object RustTemplateSupport {
    const val MODULE = "app"

    fun scaffoldModule(
        scaffold: ProjectScaffold,
        projectName: String,
        moduleTypeId: String,
        facet: RustFacet,
    ) {
        scaffold.workspace.beginModification().apply {
            addProject(projectName, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == projectName }.beginModification().apply {
            addModule(MODULE, scaffold.moduleType(moduleTypeId)).apply {
                languageLevel = scaffold.languageLevel
                addContentRoot("main", "src", setOf(RUST_CONTENT))
                putFacetData(FacetData(RustFacetCodec.tomlTable, RustFacetCodec.encode(facet)))
            }
            commit()
        }
    }

    /** Cargo package and binary names are not display names: derive a valid crate name from the project name. */
    fun crateName(projectName: String): String = projectName.trim()
        .replace(Regex("[^A-Za-z0-9_-]"), "_")
        .trim('-', '_')
        .lowercase()
        .ifEmpty { "rust_app" }

    fun libName(args: TemplateArgs): String = args.string("libName", "rust_lib").trim()
        .replace(Regex("[^A-Za-z0-9_]"), "_")
        .trim('_')
        .ifEmpty { "rust_lib" }
}

/** A Cargo binary run from the Run console. */
class RustConsoleTemplate : ProjectTemplate {
    override val id = TemplateId("rust-console")
    override val displayName = "Rust Console App"
    override val description = "A Cargo binary compiled on the device and run in CodeAssist's Run console."
    override val category = TemplateCategory.OTHER
    override val iconId = "code"
    override fun parameters(): List<TemplateParameter> = emptyList()

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val crate = RustTemplateSupport.crateName(args.name)
        RustTemplateSupport.scaffoldModule(
            scaffold, args.name, "rust-app",
            RustFacet(crateType = CrateType.BIN),
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/Cargo.toml",
            """
            [package]
            name = "$crate"
            version = "0.1.0"
            edition = "2021"

            [[bin]]
            name = "$crate"
            path = "src/main.rs"
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/src/main.rs",
            """
            fn main() {
                println!("Hello from Rust on Android!");
            }
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "README.md",
            """
            # Rust console app

            Built by the Rust plugin with the bundled Cargo and the clang shared by the NDK plugin.
            Use the Run picker entry `Rust: cargo run`. Linking needs `dev.codeassist.ndk` 1.5.0 or newer.
            """.trimIndent() + "\n",
        )
    }
}

/** A `cdylib` whose `extern "C"` functions can be called from Kotlin with `System.loadLibrary`. */
class RustJniTemplate : ProjectTemplate {
    override val id = TemplateId("rust-jni")
    override val displayName = "Rust JNI Library"
    override val description = "A Rust cdylib packaged as lib<name>.so and callable from Kotlin via JNI."
    override val category = TemplateCategory.OTHER
    override val iconId = "code"

    override fun parameters(): List<TemplateParameter> = listOf(
        TemplateParameter.Text(
            key = "libName",
            label = "Native library name",
            default = "rust_lib",
            placeholder = "rust_lib",
            help = "System.loadLibrary uses this name; the packaged file is lib<name>.so.",
        ),
    )

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val lib = RustTemplateSupport.libName(args)
        RustTemplateSupport.scaffoldModule(
            scaffold, args.name, "rust-lib",
            RustFacet(crateType = CrateType.CDYLIB, androidLibName = lib),
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/Cargo.toml",
            """
            [package]
            name = "$lib"
            version = "0.1.0"
            edition = "2021"

            [lib]
            name = "$lib"
            crate-type = ["cdylib"]
            path = "src/lib.rs"
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/src/lib.rs",
            """
            /// Called from Kotlin: external fun rustAdd(a: Int, b: Int): Int
            #[no_mangle]
            pub extern "C" fn rust_add(a: i32, b: i32) -> i32 {
                a + b
            }
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "README.md",
            """
            # Rust JNI library

            The build copies `lib$lib.so` to the Android packaging merge. In Kotlin:

            ```kotlin
            companion object { init { System.loadLibrary("$lib") } }
            external fun rustAdd(a: Int, b: Int): Int
            ```

            No JNI glue is generated: `#[no_mangle] extern "C"` is the whole contract. Linking needs the
            NDK plugin's clang service (1.5.0+).
            """.trimIndent() + "\n",
        )
    }
}

/**
 * Slint's verified Android shape (Slint 1.20+ with `backend-android-activity-06`). Registered only after the
 * spike passes; see the plan's four go/no-go checks. Keeping the sources here means the spike has something
 * concrete to build rather than a sketch.
 */
class RustSlintTemplate : ProjectTemplate {
    override val id = TemplateId("rust-slint")
    override val displayName = "Rust + Slint (Android)"
    override val description = "Experimental Slint NativeActivity app. Requires the Slint Android spike to pass."
    override val category = TemplateCategory.OTHER
    override val iconId = "code"
    override fun parameters(): List<TemplateParameter> = emptyList()

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val lib = "slint_app"
        RustTemplateSupport.scaffoldModule(
            scaffold, args.name, "rust-lib",
            RustFacet(crateType = CrateType.CDYLIB, androidLibName = lib),
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/Cargo.toml",
            """
            [package]
            name = "$lib"
            version = "0.1.0"
            edition = "2021"

            [lib]
            name = "$lib"
            crate-type = ["cdylib"]
            path = "src/lib.rs"

            [dependencies]
            slint = { version = "1.20.0", features = ["backend-android-activity-06"] }

            [target.'cfg(target_os = "android")'.dependencies]
            android-activity = "0.6"
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/src/lib.rs",
            """
            slint::include_modules!();

            #[cfg(target_os = "android")]
            #[no_mangle]
            fn android_main(app: slint::android::AndroidApp) {
                slint::android::init(app).unwrap();
                let ui = AppWindow::new().unwrap();
                ui.run().unwrap();
            }
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/src/main.slint",
            """
            export component AppWindow inherits Window {
                Text { text: "Hello from Slint on Android"; }
            }
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "README.md",
            """
            # Rust + Slint (experimental)

            The crate is a `cdylib` entered through `android_main`, with an `android.app.NativeActivity`
            manifest. This template is hidden until the on-device Slint spike passes: crate check, cdylib
            link, APK packaging with resources, and a first render on arm64.
            """.trimIndent() + "\n",
        )
    }
}
