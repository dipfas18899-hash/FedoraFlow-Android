package org.fedoraflow.core.profiler

/**
 * Safe JNI facade over `libfedoraflow_profiler.so`.
 *
 * Gracefully reports [isLoaded] = `false` and returns `null` from query methods
 * when running on host JVM unit tests or if the native library cannot be loaded.
 */
object NativeHardwareBridge {
    private const val LIB_NAME = "fedoraflow_profiler"

    val isLoaded: Boolean = try {
        System.loadLibrary(LIB_NAME)
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    private external fun nativeReadCpuTopologyJson(): String
    private external fun nativeQueryEglJson(): String
    private external fun nativeQueryVulkanJson(): String
    private external fun nativeQueryMemoryAndStorageJson(internalFilesDir: String): String
    private external fun nativeQueryAvfAndKvmJson(): String
    private external fun nativeQueryAAudioJson(): String

    fun readCpuTopologyJson(): String? = safeCall { nativeReadCpuTopologyJson() }

    fun queryEglJson(): String? = safeCall { nativeQueryEglJson() }

    fun queryVulkanJson(): String? = safeCall { nativeQueryVulkanJson() }

    fun queryMemoryAndStorageJson(internalFilesDir: String): String? =
        safeCall { nativeQueryMemoryAndStorageJson(internalFilesDir) }

    fun queryAvfAndKvmJson(): String? = safeCall { nativeQueryAvfAndKvmJson() }

    fun queryAAudioJson(): String? = safeCall { nativeQueryAAudioJson() }

    private inline fun safeCall(block: () -> String): String? {
        if (!isLoaded) return null
        return try {
            block()
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }
}
