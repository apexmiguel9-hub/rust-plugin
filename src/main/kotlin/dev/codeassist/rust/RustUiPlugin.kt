package dev.codeassist.rust

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.ide.plugin.ui.EditorLanguage
import dev.ide.plugin.ui.FileIcon
import dev.ide.plugin.ui.Overlay
import dev.ide.plugin.ui.SyntaxStyle
import dev.ide.plugin.ui.UiContext
import dev.ide.plugin.ui.UiPlugin
import dev.ide.plugin.ui.UiRegistration
import dev.ide.platform.log.Log
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val uiLog = Log.logger("RustUi", RustPlugin.ID)

/**
 * The UI facet: syntax, the file icon, and the floating Run console.
 *
 * No bottom tab is added: the console is an [Overlay], so it can appear over whatever screen the user is on
 * and render nothing until the engine facet has a Cargo transcript to show.
 */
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
        ui.overlay(
            Overlay("dev.codeassist.rust.runConsole") { ctx -> RustRunOverlay(ctx) }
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

@Composable
@Suppress("UNUSED_PARAMETER")
private fun RustRunOverlay(ctx: UiContext) {
    // Cargo runs in the build process; this overlay composes in the main one. The shared state file is the
    // only thing both can see, so poll it instead of holding a StateFlow from the wrong process.
    var state by remember { mutableStateOf(RustRunConsole.readSnapshot()) }
    LaunchedEffect(Unit) {
        while (true) {
            state = RustRunConsole.readSnapshot()
            delay(200)
        }
    }
    LaunchedEffect(state.visible, state.running, state.ok) {
        uiLog.info("overlay snapshot: visible=${state.visible} running=${state.running} ok=${state.ok}")
    }
    if (!state.visible) return

    var input by remember { mutableStateOf("") }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }

    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp), contentAlignment = Alignment.TopCenter) {
        Card(
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .padding(top = 68.dp)
                .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
                .widthIn(min = 280.dp, max = 460.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, amount ->
                        change.consume()
                        offsetX += amount.x
                        offsetY += amount.y
                    }
                },
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.title.ifBlank { "Rust" }, style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.weight(1f))
                    val status = when {
                        state.running -> "running"
                        state.ok == true -> "ok"
                        state.ok == false -> "failed"
                        else -> ""
                    }
                    if (status.isNotBlank()) {
                        Text(status, style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(onClick = { RustRunConsole.clearFromUi() }) { Text("✕") }
                }

                Text("Salida:", style = MaterialTheme.typography.labelMedium)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 80.dp, max = 220.dp)
                        .padding(top = 4.dp, bottom = 8.dp)
                        .background(Color(0x99111111), RoundedCornerShape(8.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(8.dp),
                ) {
                    Text(
                        state.output.ifBlank { "(sin salida)" },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("input:") },
                    singleLine = true,
                    enabled = state.acceptingInput,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(modifier = Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            if (input.isNotBlank()) {
                                RustRunConsole.writeInput(input)
                                input = ""
                            }
                        },
                        enabled = state.acceptingInput && input.isNotBlank(),
                    ) { Text("Enviar") }
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (state.acceptingInput) "El proceso sigue activo" else "Proceso terminado",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (!state.acceptingInput && state.output.isNotBlank()) {
                    Text(
                        "Para enviar otra línea, vuelve a ejecutar la tarea.",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
