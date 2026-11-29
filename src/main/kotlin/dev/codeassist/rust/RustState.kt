package dev.codeassist.rust

import java.nio.file.Path

/** Shared by the engine facet's tasks; both facets load from one APK on one classloader. */
object RustState {
    /** Directories the build wrote into, keyed by module, for the Android packaging merge. */
    @Volatile
    var nativeDirs: Map<String, List<Path>> = emptyMap()

    /**
     * Slint is a spike, not a promise. The template is shipped but hidden until the four go/no-go checks in
     * the plan pass on a real device; flip this only after that run.
     */
    const val SLINT_TEMPLATE_ENABLED = false
}
