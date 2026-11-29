package dev.codeassist.rust

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

class RustRunConsoleTest {

    @TempDir
    lateinit var dataDir: Path

    @Test
    fun `input is forwarded while the process is alive and closed afterwards`() = runBlocking {
        val console = RustRunConsole(dataDir)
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

    @Test
    fun `transcript is shared through the data directory`() = runBlocking {
        RustRunConsole.configure(dataDir)
        val console = RustRunConsole(dataDir)

        console.begin("Rust run — app", acceptsInput = false)
        console.append("Hello from Rust on Android!")
        val seen = RustRunConsole.readSnapshot()

        assertTrue(seen.visible)
        assertTrue(seen.running)
        assertTrue(seen.output.contains("Hello from Rust on Android!"))
        assertTrue(Files.exists(dataDir.resolve("run-console.state")))

        RustRunConsole.writeInput("next line")
        console.finish(ok = true)
        assertFalse(RustRunConsole.readSnapshot().acceptingInput)
    }
}
