rootProject.name = "rust-plugin"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Set -PcodeassistSpiLocal=true when testing against a CodeAssist checkout that published the SPI
        // artifacts to ~/.m2 with the coordinates JitPack serves.
        if (providers.gradleProperty("codeassistSpiLocal").orNull == "true") {
            mavenLocal { content { includeGroup("com.github.tyron12233.CodeAssist") } }
        }
        mavenCentral()
        google()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.tyron12233.CodeAssist") }
        }
    }
}
