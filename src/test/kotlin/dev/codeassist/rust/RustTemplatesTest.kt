package dev.codeassist.rust

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RustTemplatesTest {
    @Test
    fun `project display names become valid Cargo crate names`() {
        assertEquals("my_app", RustTemplateSupport.crateName("My App"))
        assertEquals("my_app", RustTemplateSupport.crateName("  My App  "))
        assertEquals("rust_app", RustTemplateSupport.crateName("!!!"))
        assertEquals("my-app_2", RustTemplateSupport.crateName("My-App 2"))
    }
}
