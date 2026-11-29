package dev.codeassist.rust

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** What the user sees if they launch this app directly: it exists to be discovered by CodeAssist. */
class PluginInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(
            TextView(this).apply {
                setPadding(48, 48, 48, 48)
                text = buildString {
                    appendLine("CodeAssist Rust")
                    appendLine()
                    appendLine("A plugin for CodeAssist, not an app of its own.")
                    appendLine()
                    appendLine("It adds rust-analyzer, Cargo build/run tasks and Android cdylib packaging.")
                    appendLine("Cargo check works without the NDK plugin; linking uses its clang service.")
                    appendLine()
                    appendLine("Open CodeAssist, then Settings and tools > Plugins to allow it to run.")
                }
            }
        )
    }
}
