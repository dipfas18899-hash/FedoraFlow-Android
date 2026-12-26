package org.fedoraflow.core.profiler

import org.fedoraflow.core.model.GpuVendor

/**
 * Pure JVM classifier mapping Vulkan PCI/Khronos vendor IDs and GL/EGL strings
 * to [GpuVendor].
 */
object GpuVendorClassifier {
    const val VENDOR_QUALCOMM = 0x5143
    const val VENDOR_ARM = 0x13B5
    const val VENDOR_POWERVR = 0x1010
    const val VENDOR_AMD = 0x1002
    const val VENDOR_SAMSUNG = 0x144D

    private val armWordRegex = Regex("""\barm\b""")

    fun classify(
        vendorId: Int = 0,
        renderer: String = "",
        eglVendor: String = ""
    ): GpuVendor {
        classifyByVendorId(vendorId)?.let { return it }

        val combined = "$renderer $eglVendor".lowercase()
        return when {
            combined.contains("adreno") ||
                combined.contains("qualcomm") ||
                combined.contains("turnip") ||
                combined.contains("freedreno") -> GpuVendor.ADRENO

            combined.contains("mali") ||
                combined.contains("immortalis") ||
                combined.contains("panfrost") ||
                combined.contains("valhall") ||
                combined.contains("bifrost") ||
                combined.contains("midgard") ||
                armWordRegex.containsMatchIn(combined) -> GpuVendor.MALI

            combined.contains("powervr") ||
                combined.contains("imagination") ||
                combined.contains("imgtec") ||
                combined.contains("rogue") ||
                combined.contains("bxm") ||
                combined.contains("bxt") -> GpuVendor.POWERVR

            combined.contains("xclipse") ||
                combined.contains("samsung") ||
                combined.contains("radeon") ||
                combined.contains("amd") -> GpuVendor.XCLIPSE

            else -> GpuVendor.UNKNOWN
        }
    }

    fun classifyByVendorId(vendorId: Int): GpuVendor? = when (vendorId) {
        VENDOR_QUALCOMM -> GpuVendor.ADRENO
        VENDOR_ARM -> GpuVendor.MALI
        VENDOR_POWERVR -> GpuVendor.POWERVR
        VENDOR_AMD, VENDOR_SAMSUNG -> GpuVendor.XCLIPSE
        else -> null
    }

    fun parseVendorId(value: String?): Int {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return 0
        return if (trimmed.startsWith("0x", ignoreCase = true)) {
            trimmed.substring(2).toIntOrNull(16) ?: 0
        } else {
            trimmed.toIntOrNull(10) ?: 0
        }
    }
}
