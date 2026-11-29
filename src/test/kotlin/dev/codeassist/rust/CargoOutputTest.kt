package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CargoOutputTest {
    @Test
    fun `reads a compiler diagnostic with its source location`() {
        val json = """
            {"reason":"compiler-artifact","package_id":"x 0.1.0","manifest_path":"/p/Cargo.toml","target":{}}
            {"reason":"compiler-message","package_id":"x 0.1.0","manifest_path":"/p/Cargo.toml","message":{"message":"cannot find value `y` in this scope","code":{"code":"E0425"},"level":"error","spans":[{"file_name":"src/main.rs","byte_start":0,"byte_end":1,"line_start":3,"line_end":3,"column_start":5,"column_end":6}]}}
            not json at all
        """.trimIndent()

        val parsed = CargoOutput.parse(json)
        assertEquals(1, parsed.size)
        assertEquals("error", parsed[0].level)
        assertEquals("cannot find value `y` in this scope", parsed[0].message)
        assertEquals("src/main.rs", parsed[0].file)
        assertEquals(3, parsed[0].line)
        assertEquals(5, parsed[0].column)
    }

    @Test
    fun `unescapes quotes newlines and tabs in messages`() {
        assertEquals("a \"b\"\n\tc\\d", CargoOutput.unescape("a \\\"b\\\"\\n\\tc\\\\d"))
    }

    @Test
    fun `ignores lines that are not diagnostic objects`() {
        val parsed = CargoOutput.parse("{\"reason\":\"build-finished\",\"success\":false}")
        assertTrue(parsed.isEmpty())
    }
}
