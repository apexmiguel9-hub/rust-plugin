package dev.codeassist.rust

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class RustRunConsoleTest {

    @Test
    fun `input is forwarded while the process is alive and closed afterwards`() = runBlocking {
        val console = RustRunConsole()
        val stdin = ByteArrayOutputStream()

        console.begin("Rust run — app", acceptsInput = true)
        console.attachStdin(stdin)
        assertTrue(console.state.first().acceptingInput)

        assertTrue(console.sendInput("hola"))
        assertTrue(stdin.toString(Charsets.UTF_8) == "hola\n")
        assertTrue(console.state.first().output.contains("> hola"))

        console.finish(ok = true)
        assertFalse(console.state.first().acceptingInput)
        assertFalse(console.sendInput("otra"))
    }
}
