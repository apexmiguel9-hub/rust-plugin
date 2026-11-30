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

    @Test
    fun `JNI names encode the package, class and method`() {
        assertEquals(
            "Java_com_example_demo_MainActivity_add",
            RustJni.shortSymbol("com.example.demo", "MainActivity", "add"),
        )
        assertEquals(
            "Java_com_example_my_1app_MainActivity_stringFromJNI",
            RustJni.shortSymbol("com.example.my_app", "MainActivity", "stringFromJNI"),
        )
    }

    @Test
    fun `JNI escaping keeps the JVM and the exported symbol in agreement`() {
        assertEquals("a_1b", RustJni.mangle("a_b"))
        assertEquals("com_0002dexample", RustJni.mangle("com-example"))
    }
}
