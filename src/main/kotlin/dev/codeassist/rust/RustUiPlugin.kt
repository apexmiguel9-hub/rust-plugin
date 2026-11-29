package dev.codeassist.rust

import dev.ide.plugin.ui.EditorLanguage
import dev.ide.plugin.ui.FileIcon
import dev.ide.plugin.ui.SyntaxStyle
import dev.ide.plugin.ui.UiPlugin
import dev.ide.plugin.ui.UiRegistration

/** The UI facet: syntax, comments and the file icon. No new bottom tab, no Compose of its own. */
class RustUiPlugin : UiPlugin {
    override val id: String = RustPlugin.ID

    override fun contribute(ui: UiRegistration) {
        ui.editorLanguage(
            EditorLanguage(
                id = RustPlugin.RUST_LANGUAGE,
                suffixes = listOf(RustPlugin.SUFFIX),
                syntax = SyntaxStyle.C_FAMILY,
                keywords = KEYWORDS,
                lineComment = "//",
                blockCommentOpen = "/*",
                blockCommentClose = "*/",
                // Attributes are written #[derive(...)] and should colour like preprocessor directives.
                directivePrefix = "#",
                stringPrefixes = setOf("br", "rb", "r"),
            ),
        )
        ui.fileIcon(
            FileIcon(
                id = RustPlugin.RUST_LANGUAGE,
                suffixes = listOf(RustPlugin.SUFFIX),
                badge = "R",
                color = 0xFFDEA584,
            ),
        )
    }

    private companion object {
        val KEYWORDS: Set<String> = setOf(
            "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum",
            "extern", "false", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod",
            "move", "mut", "pub", "ref", "return", "self", "Self", "static", "struct", "super",
            "trait", "true", "type", "unsafe", "use", "where", "while",
            "i8", "i16", "i32", "i64", "i128", "isize", "u8", "u16", "u32", "u64", "u128", "usize",
            "f32", "f64", "bool", "char", "str", "String", "Vec", "Option", "Result",
        )
    }
}
