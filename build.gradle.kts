// The Rust plugin: edit, build and package Rust inside CodeAssist, shipped as its own Android app.
//
// The toolchain is produced outside this build by tools/rust-toolchain/build-rust-toolchain.sh. This module
// packages whatever that script left behind. Building without it produces a plugin that installs and reports
// "no Rust toolchain for this device's ABI", which is the same state a user on an unsupported ABI sees.
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.application)
    // Needed by the floating run-console overlay in the UI facet. The runtime comes off the IDE at load time.
    alias(libs.plugins.kotlin.compose)
}

/** Where `build-rust-toolchain.sh` put its output. Override with `-Prust.toolchain.dir=…`. */
val toolchainOut: File =
    (providers.gradleProperty("rust.toolchain.dir").orNull?.let(::File)
        ?: rootProject.file("tools/rust-toolchain/build/out"))

val toolchainLibs: File = File(toolchainOut, "jniLibs")
val toolchainAssets: File = File(toolchainOut, "assets")

val allHostAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
val builtHostAbis: List<String> = (providers.gradleProperty("rust.abis").orNull
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOf("arm64-v8a"))
    .filter { File(toolchainLibs, it).isDirectory }

android {
    namespace = "dev.codeassist.rust"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.codeassist.rust"
        // The IDE's own floor: this code runs inside the IDE's process.
        minSdk = 26
        targetSdk = 36
        versionCode = 15
        versionName = "0.1.14"
    }

    signingConfigs {
        val keystoreProps = Properties().apply {
            val f = rootProject.file("keystore.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        fun signingValue(key: String, prop: String, env: String): String? =
            keystoreProps.getProperty(key) ?: (findProperty(prop) as String?) ?: System.getenv(env)

        val storeFileResolved = signingValue("storeFile", "RELEASE_STORE_FILE", "RELEASE_STORE_FILE")
            ?.let { rootProject.file(it) }
        if (storeFileResolved != null && storeFileResolved.exists()) {
            create("release") {
                storeFile = storeFileResolved
                storePassword = signingValue("storePassword", "RELEASE_STORE_PASSWORD", "RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS", "RELEASE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // Never minify a plugin: the IDE loads the entry points by the names in the packaged manifest.
        getByName("debug") { isMinifyEnabled = false }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // One APK per staged host ABI. The first release stages arm64-v8a only.
    splits {
        abi {
            isEnable = builtHostAbis.isNotEmpty()
            reset()
            include(*builtHostAbis.toTypedArray())
            isUniversalApk = providers.gradleProperty("rust.universalApk").isPresent
        }
    }

    // Executables must be real files in the installer-managed library directory.
    sourceSets["main"].jniLibs.srcDir(toolchainLibs)
    // Runner experiment: copies a built binary out of the no-exec FUSE project mount before loading it.
    sourceSets["main"].jniLibs.srcDir(rootProject.file("jniLibs"))
    // The staging script already wrote one named zip; the plugin reads it through its classloader.
    sourceSets["main"].assets.srcDir(toolchainAssets)

    packaging {
        jniLibs.useLegacyPackaging = true
    }
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }

dependencies {
    compileOnly(platform(libs.codeassist.plugin.bom))
    testImplementation(platform(libs.codeassist.plugin.bom))

    // Compiled against, never bundled: the IDE's classloader is the parent of the plugin's.
    compileOnly("com.github.tyron12233.CodeAssist:plugin-api")
    compileOnly("com.github.tyron12233.CodeAssist:plugin-ui-api")
    compileOnly("com.github.tyron12233.CodeAssist:build-api")
    compileOnly("com.github.tyron12233.CodeAssist:language-api")
    compileOnly("com.github.tyron12233.CodeAssist:analysis-api")
    compileOnly("com.github.tyron12233.CodeAssist:project-model-api")
    compileOnly("com.github.tyron12233.CodeAssist:lsp-api")
    compileOnly(libs.kotlinx.coroutines.core)

    compileOnly(libs.androidx.compose.runtime)
    compileOnly(libs.androidx.compose.foundation)
    compileOnly(libs.androidx.compose.ui)
    compileOnly(libs.androidx.compose.material3)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.core)
    // The Compose compiler plugin checks the runtime on the JVM test classpath too, even though the APK
    // never bundles it: the IDE supplies it at load time.
    testImplementation(libs.androidx.compose.runtime)
    testImplementation(libs.androidx.compose.foundation)
    testImplementation(libs.androidx.compose.ui)
    testImplementation(libs.androidx.compose.material3)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation("com.github.tyron12233.CodeAssist:plugin-api")
    testImplementation("com.github.tyron12233.CodeAssist:build-api")
    testImplementation("com.github.tyron12233.CodeAssist:language-api")
    testImplementation("com.github.tyron12233.CodeAssist:analysis-api")
    testImplementation("com.github.tyron12233.CodeAssist:project-model-api")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { freeCompilerArgs.add("-Xjdk-release=17") }
}
