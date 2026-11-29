package dev.codeassist.rust

/**
 * The part of Cargo's JSON diagnostic stream the build console needs.
 *
 * Cargo writes one JSON object per line. Parsing with a full JSON library would add a dependency the IDE
 * already supplies on the UI side but the engine facet cannot rely on, so this reads only the fields it uses.
 * It is deliberately small enough to test without a compiler or a device.
 */
data class CargoMessage(
    val level: String,
    val message: String,
    val file: String? = null,
    val line: Int? = null,
    val column: Int? = null,
)

object CargoOutput {
    /**
     * Reads the `compiler-message` records of a `cargo --message-format=json` stream.
     * Malformed or unrelated lines are ignored; a trailing truncated line costs at most one diagnostic.
     */
    fun parse(text: String): List<CargoMessage> = text.lineSequence().mapNotNull { line ->
        if (!line.trimStart().startsWith("{")) return@mapNotNull null
        // Only compiler-message records carry a nested "message" object with "level" and "spans".
        val start = line.indexOf("\"message\":{")
        if (start < 0) return@mapNotNull null
        val inner = line.substring(start + "\"message\":".length)
        val level = string(inner, "level") ?: return@mapNotNull null
        val message = string(inner, "message") ?: return@mapNotNull null
        CargoMessage(
            level = level,
            message = unescape(message),
            file = string(inner, "file_name"),
            line = number(inner, "line_start"),
            column = number(inner, "column_start"),
        )
    }.toList()

    /** Finds a JSON string value by key without interpreting nested objects. */
    private fun string(line: String, key: String): String? {
        val at = line.indexOf("\"$key\"")
        if (at < 0) return null
        var cursor = at + key.length + 1 // the closing quote of the key
        while (cursor < line.length && line[cursor] != ':') cursor++
        cursor++ // skip ':'
        while (cursor < line.length && line[cursor].isWhitespace()) cursor++
        if (cursor >= line.length || line[cursor] != '"') return null
        cursor++
        val value = StringBuilder()
        while (cursor < line.length) {
            val c = line[cursor++]
            if (c == '\\' && cursor < line.length) {
                value.append(c).append(line[cursor++])
            } else if (c == '"') {
                return value.toString()
            } else {
                value.append(c)
            }
        }
        return null
    }

    private fun number(line: String, key: String): Int? {
        val at = line.indexOf("\"$key\"")
        if (at < 0) return null
        var cursor = at + key.length + 1 // the closing quote of the key
        while (cursor < line.length && line[cursor] != ':') cursor++
        cursor++ // skip ':'
        while (cursor < line.length && line[cursor].isWhitespace()) cursor++
        val start = cursor
        while (cursor < line.length && line[cursor].isDigit()) cursor++
        return if (cursor > start) line.substring(start, cursor).toIntOrNull() else null
    }

    /** Handles the escapes rustc actually emits in diagnostics: quotes, newlines, tabs and backslashes. */
    internal fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            if (c != '\\' || i >= value.length) {
                out.append(c)
                continue
            }
            when (val escaped = value[i++]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    if (i + 4 <= value.length) {
                        val hex = value.substring(i, i + 4)
                        hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                        i += 4
                    }
                }
                else -> out.append(escaped)
            }
        }
        return out.toString()
    }
}
