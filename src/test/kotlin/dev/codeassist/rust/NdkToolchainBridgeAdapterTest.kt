package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class NdkToolchainBridgeAdapterTest {
    /** Stands in for the NDK plugin's object from its own classloader: no shared interface, no cast. */
    @Suppress("unused")
    class ForeignService {
        fun prepare(): Map<String, Any> = mapOf(
            "status" to "ready", "ready" to true, "version" to "1.5.0", "reason" to "",
        )
        fun driver() = Paths.get("/data/app/libllvmtools.so")
        fun linker() = Paths.get("/data/app/libld-gnu-lld.so")
        fun libraryDir() = Paths.get("/data/app/lib")
        fun environment(): Map<String, String> = mapOf("LD_LIBRARY_PATH" to "/data/app/lib")
        fun linkFlags(abi: String, shared: Boolean): List<String> = listOf("--target=aarch64", "shared=$shared", abi)
        fun apiLevel(): Int = 26
    }

    private val adapter = NdkToolchainBridgeAdapter.resolve(ForeignService(), null)

    @Test
    fun `binds structurally without an interface cast`() {
        assertTrue(adapter.available)
        assertTrue(adapter.prepare().ready)
        assertEquals("1.5.0", adapter.prepare().version)
        assertEquals(Paths.get("/data/app/libllvmtools.so"), adapter.driver())
        assertEquals(26, adapter.apiLevel())
        assertEquals(listOf("--target=aarch64", "shared=true", "arm64-v8a"), adapter.linkFlags("arm64-v8a", true))
        assertEquals("/data/app/lib", adapter.environment()["LD_LIBRARY_PATH"])
    }

    @Test
    fun `missing methods degrade to null rather than throwing`() {
        assertNull(adapter.sysroot())
        assertNull(adapter.resourceDir())
        assertTrue(adapter.commonFlags("arm64-v8a").isEmpty())
    }

    @Test
    fun `absent service is reported as unavailable`() {
        val absent = NdkToolchainBridgeAdapter.resolve(null, null)
        assertFalse(absent.available)
        assertNull(absent.driver())
        assertFalse(absent.prepare().ready)
    }
}
