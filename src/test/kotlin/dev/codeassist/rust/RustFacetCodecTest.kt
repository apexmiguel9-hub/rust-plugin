package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class RustFacetCodecTest {
    @Test
    fun `round trips a fully configured facet`() {
        val facet = RustFacet(
            crateType = CrateType.CDYLIB,
            profile = "release",
            features = listOf("ffi", "log"),
            rustflags = listOf("-Cdebuginfo=0"),
            target = "aarch64-linux-android",
            androidLibName = "rust_lib",
            cargoArgs = listOf("--locked"),
        )
        assertEquals(facet, RustFacetCodec.decode(RustFacetCodec.encode(facet)))
        assertEquals("rust", RustFacetCodec.tomlTable)
    }

    @Test
    fun `omits unset fields so the values stay TOML representable`() {
        val values = RustFacetCodec.encode(RustFacet())
        assertFalse(values.containsKey("androidLibName"))
        assertFalse(values.containsKey("features"))
        assertEquals("BIN", values["crateType"])
        assertEquals(CrateType.BIN, RustFacetCodec.decode(values).crateType)
    }

    @Test
    fun `falls back safely on unknown enum values`() {
        assertEquals(CrateType.BIN, RustFacetCodec.decode(mapOf("crateType" to "WASM")).crateType)
    }
}
