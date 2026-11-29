package dev.codeassist.rust

import dev.ide.platform.ServiceKey
import dev.ide.platform.log.Logger
import java.nio.file.Path

/**
 * Resolves the NDK plugin's toolchain service without sharing classes with it.
 *
 * Installed plugins have separate classloaders: each loads its own copy of a bridge interface, so casting the
 * resolved object would throw even though the service is present. The container keys services by the string id
 * of their [ServiceKey], and every contract member is a JDK type, so a structural binding by method name is
 * both stable and classloader-safe. The canonical contract is `dev.codeassist.ndk:ndk-toolchain-api`.
 */
val NDK_TOOLCHAIN_SERVICE_ID = "dev.codeassist.ndk.toolchain"
val NDK_TOOLCHAIN_KEY = ServiceKey<Any>(NDK_TOOLCHAIN_SERVICE_ID)

class NdkToolchainBridgeAdapter private constructor(
    private val service: Any?,
    private val log: Logger?,
) {
    val available: Boolean get() = service != null

    data class PrepareResult(
        val ready: Boolean,
        val version: String = "",
        val reason: String = "",
    )

    fun prepare(): PrepareResult {
        val value = call("prepare") as? Map<*, *> ?: return PrepareResult(
            false,
            reason = "The NDK toolchain service did not answer prepare()",
        )
        return PrepareResult(
            ready = value["ready"] == true || value["status"] == "ready",
            version = value["version"]?.toString().orEmpty(),
            reason = value["reason"]?.toString().orEmpty(),
        )
    }

    fun driver(): Path? = call("driver") as? Path
    fun linker(): Path? = call("linker") as? Path
    fun libraryDir(): Path? = call("libraryDir") as? Path
    fun sysroot(): Path? = call("sysroot") as? Path
    fun resourceDir(): Path? = call("resourceDir") as? Path
    fun runLauncher(): Path? = call("runLauncher") as? Path
    fun hostAbi(): String = call("hostAbi")?.toString().orEmpty()
    fun apiLevel(): Int = call("apiLevel") as? Int ?: 0
    fun clangTarget(abi: String): String = call("clangTarget", abi)?.toString().orEmpty()
    fun rustTarget(abi: String): String = call("rustTarget", abi)?.toString().orEmpty()
    fun commonFlags(abi: String): List<String> = strings(call("commonFlags", abi))
    fun linkFlags(abi: String, shared: Boolean): List<String> = strings(call("linkFlags", abi, shared))

    fun environment(): Map<String, String> {
        val value = call("environment") as? Map<*, *> ?: return emptyMap()
        return value.entries.associate { (key, item) -> key.toString() to item.toString() }
    }

    private fun strings(value: Any?): List<String> =
        (value as? List<*>)?.filterIsInstance<String>() ?: emptyList()

    private fun call(name: String, vararg args: Any?): Any? {
        val target = service ?: return null
        val method = target.javaClass.methods.firstOrNull {
            it.name == name && it.parameterCount == args.size && it.parameterTypes.indices.all { i ->
                accepts(it.parameterTypes[i], args[i])
            }
        }
        if (method == null) {
            log?.warn("the NDK toolchain service has no $name()")
            return null
        }
        return try {
            method.invoke(target, *args)
        } catch (t: Throwable) {
            log?.warn("could not call NDK toolchain $name()", t)
            null
        }
    }

    private fun accepts(type: Class<*>, value: Any?): Boolean {
        if (value == null) return !type.isPrimitive
        if (!type.isPrimitive) return type.isAssignableFrom(value.javaClass)
        return when (type) {
            java.lang.Boolean.TYPE -> value is Boolean
            java.lang.Integer.TYPE -> value is Int
            java.lang.Long.TYPE -> value is Long
            java.lang.Double.TYPE -> value is Double
            java.lang.Float.TYPE -> value is Float
            java.lang.Short.TYPE -> value is Short
            java.lang.Byte.TYPE -> value is Byte
            java.lang.Character.TYPE -> value is Char
            else -> false
        }
    }

    companion object {
        fun resolve(service: Any?, log: Logger?): NdkToolchainBridgeAdapter =
            NdkToolchainBridgeAdapter(service, log)
    }
}
