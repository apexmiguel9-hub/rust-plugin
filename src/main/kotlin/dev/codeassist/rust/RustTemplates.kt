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
    const val COMPILE_SDK = 36

    fun scaffoldModule(
        scaffold: ProjectScaffold,
        projectName: String,
        moduleTypeId: String,
        facet: RustFacet,
        android: Map<String, Any?>? = null,
        rustRoot: String = "src",
    ) {
        scaffold.workspace.beginModification().apply {
            addProject(projectName, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == projectName }.beginModification().apply {
            addModule(MODULE, scaffold.moduleType(moduleTypeId)).apply {
                languageLevel = scaffold.languageLevel
                addContentRoot("main", rustRoot, setOf(RUST_CONTENT))
                putFacetData(FacetData(RustFacetCodec.tomlTable, RustFacetCodec.encode(facet)))
                // The Android facet belongs to a module type we do not link against; write it by table name,
                // exactly as the NDK plugin does. Its codec reads it back when the host opens the project.
                android?.let { putFacetData(FacetData("android", it)) }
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

/** JNI's short-name rule, from the spec's "Resolving Native Method Names". */
internal object RustJni {
    fun shortSymbol(packageName: String, className: String, methodName: String): String =
        "Java_" + mangle("$packageName.$className".replace('.', '/')) + "_" + mangle(methodName)

    /** `/` separates packages; every other non-alphanumeric character is escaped as JNI requires. */
    fun mangle(text: String): String = buildString {
        for (c in text) when {
            c == '/' -> append('_')
            c == '_' -> append("_1")
            c == ';' -> append("_2")
            c == '[' -> append("_3")
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> append(c)
            else -> append("_0").append(c.code.toString(16).padStart(4, '0'))
        }
    }
}

/**
 * The hybrid Android app: Kotlin or Java UI, Rust cdylib behind JNI. This is the Rust counterpart of the
 * NDK plugin's `Native C++ App` template, including a real launcher activity and manifest so the host
 * assembles and installs an APK. No JNI crate or glue library is needed: the exported function uses raw
 * ABI-compatible pointer arguments and returns an `i32`, which is `jint` on Android.
 */
class RustNativeAppTemplate : ProjectTemplate {
    override val id = TemplateId("rust-native-app")
    override val displayName = "Native Rust App"
    override val description = "An Android app in Java or Kotlin that calls Rust through JNI, compiled on the device."
    override val category = TemplateCategory.ANDROID
    override val iconId = "module.android"

    override fun parameters(): List<TemplateParameter> = listOf(
        TemplateParameter.Choice(
            key = "language",
            label = "Language",
            options = listOf(
                TemplateParameter.Choice.Option("kotlin", "Kotlin"),
                TemplateParameter.Choice.Option("java", "Java"),
            ),
            help = "The language of the app's own code. The native half is Rust either way.",
        ),
        TemplateParameter.Text(
            key = "libName",
            label = "Native library name",
            default = "rust_lib",
            placeholder = "rust_lib",
            help = "System.loadLibrary uses this name; the packaged file is lib<name>.so.",
        ),
        TemplateParameter.Choice(
            key = "minSdk",
            label = "Minimum SDK",
            options = listOf(
                TemplateParameter.Choice.Option("26", "API 26 (Android 8.0)"),
                TemplateParameter.Choice.Option("24", "API 24 (Android 7.0)"),
                TemplateParameter.Choice.Option("29", "API 29 (Android 10)"),
                TemplateParameter.Choice.Option("33", "API 33 (Android 13)"),
            ),
            help = "Lowest Android version the app supports, and the platform Rust is compiled against.",
        ),
    )

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val kotlin = args.string("language", "kotlin").equals("kotlin", ignoreCase = true)
        val lib = RustTemplateSupport.libName(args)
        val minSdk = args.int("minSdk", 26)
        val pkg = args.packageName
        val symbol = RustJni.shortSymbol(pkg, "MainActivity", "add")
        val packagePath = pkg.replace('.', '/')

        RustTemplateSupport.scaffoldModule(
            scaffold = scaffold,
            projectName = args.name,
            moduleTypeId = "android-app",
            facet = RustFacet(crateType = CrateType.CDYLIB, androidLibName = lib),
            android = mapOf(
                "namespace" to pkg,
                "compileSdk" to RustTemplateSupport.COMPILE_SDK,
                "minSdk" to minSdk,
                "targetSdk" to RustTemplateSupport.COMPILE_SDK,
            ),
            rustRoot = "src/main/rust",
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
            path = "src/main/rust/lib.rs"
            """.trimIndent() + "\n",
        )
        scaffold.writeText(
            "${RustTemplateSupport.MODULE}/src/main/rust/lib.rs",
            """
            use std::ffi::c_void;

            /// Called from ${if (kotlin) "Kotlin" else "Java"}: `external fun add(a: Int, b: Int): Int`.
            /// The JVM resolves the exported name by package, class and method; do not rename it alone.
            #[no_mangle]
            pub extern "C" fn $symbol(
                _env: *mut c_void,
                _thiz: *mut c_void,
                a: i32,
                b: i32,
            ) -> i32 {
                a + b
            }
            """.trimIndent() + "\n",
        )
        if (kotlin) {
            scaffold.writeText("app/src/main/kotlin/$packagePath/MainActivity.kt", kotlinActivity(pkg, lib))
        } else {
            scaffold.writeText("app/src/main/java/$packagePath/MainActivity.java", javaActivity(pkg, lib))
        }
        scaffold.writeText("app/src/main/AndroidManifest.xml", manifest(pkg))
        scaffold.writeText("app/src/main/res/values/strings.xml", strings(args.name))
        scaffold.writeText("README.md", readme(lib, kotlin, symbol))
    }

    private fun kotlinActivity(pkg: String, lib: String) = """
        package $pkg

        import android.app.Activity
        import android.os.Bundle
        import android.view.Gravity
        import android.widget.TextView

        class MainActivity : Activity() {
            /** Implemented in Rust: app/src/main/rust/lib.rs. */
            external fun add(a: Int, b: Int): Int

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                setContentView(TextView(this).apply {
                    text = "2 + 2 = ${'$'}{add(2, 2)} (from Rust)"
                    textSize = 22f
                    gravity = Gravity.CENTER
                })
            }

            companion object {
                init {
                    System.loadLibrary("$lib")
                }
            }
        }
    """.trimIndent() + "\n"

    private fun javaActivity(pkg: String, lib: String) = """
        package $pkg;

        import android.app.Activity;
        import android.os.Bundle;
        import android.view.Gravity;
        import android.widget.TextView;

        public class MainActivity extends Activity {
            static {
                System.loadLibrary("$lib");
            }

            /** Implemented in Rust: app/src/main/rust/lib.rs. */
            public native int add(int a, int b);

            @Override
            protected void onCreate(Bundle savedInstanceState) {
                super.onCreate(savedInstanceState);
                TextView text = new TextView(this);
                text.setText("2 + 2 = " + add(2, 2) + " (from Rust)");
                text.setTextSize(22f);
                text.setGravity(Gravity.CENTER);
                setContentView(text);
            }
        }
    """.trimIndent() + "\n"

    private fun manifest(pkg: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">

            <application
                android:label="@string/app_name"
                android:theme="@android:style/Theme.Material.Light.DarkActionBar">
                <activity android:name=".MainActivity" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>

        </manifest>
    """.trimIndent() + "\n"

    private fun strings(appName: String) = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <string name="app_name">$appName</string>
        </resources>
    """.trimIndent() + "\n"

    private fun readme(lib: String, kotlin: Boolean, symbol: String) = """
        # Native Rust app

        An Android app whose ${if (kotlin) "Kotlin" else "Java"} code calls Rust through JNI. Build and Run
        assemble a signed APK; the host compiles ${if (kotlin) "Kotlin" else "Java"}, and the Rust plugin
        compiles `lib$lib.so` with Cargo and the NDK plugin's clang.

        - `${if (kotlin) "external fun" else "native"} add(a, b)` is implemented in `app/src/main/rust/lib.rs`.
        - The exported symbol `$symbol` encodes the package, `MainActivity` and the method name. Renaming any
          of those means regenerating the function name too, or the JVM will throw `UnsatisfiedLinkError`.
        - `androidLibName = "$lib"` in `app/module.toml` and `System.loadLibrary("$lib")` must match the
          `[lib] name` in `Cargo.toml`.
    """.trimIndent() + "\n"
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
