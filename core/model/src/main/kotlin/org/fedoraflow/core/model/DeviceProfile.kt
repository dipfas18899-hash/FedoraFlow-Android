package org.fedoraflow.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class GpuVendor {
    ADRENO,
    MALI,
    POWERVR,
    XCLIPSE,
    UNKNOWN
}

@Serializable
enum class GpuStack(val displayName: String) {
    TURNIP_ZINK("Mesa Turnip + Zink (Vulkan)"),
    VIRGL_ANGLE("VirGL + ANGLE (Vulkan)"),
    LLVMPIPE("LLVMpipe (Software Fallback)")
}

@Serializable
enum class RuntimeMode(val displayName: String) {
    AVF_VM("Mode A · AVF Linux VM"),
    PROOT("Mode B · Universal PRoot")
}

@Serializable
enum class DesktopEnvironment(
    val id: String,
    val displayName: String,
    val startCommand: String,
    val approxSizeMb: Int
) {
    XFCE4(
        id = "xfce4",
        displayName = "XFCE4 (Default)",
        startCommand = "dbus-launch --exit-with-session startxfce4",
        approxSizeMb = 620
    ),
    LXQT(
        id = "lxqt",
        displayName = "LXQt (Lightweight)",
        startCommand = "dbus-launch --exit-with-session startlxqt",
        approxSizeMb = 440
    )
}

@Serializable
data class CpuCluster(
    val coreIndices: List<Int>,
    val role: String, // "LITTLE", "BIG", "PRIME", "UNKNOWN"
    val minMhz: Int,
    val maxMhz: Int
)

@Serializable
data class SocInfo(
    val model: String,
    val hardware: String,
    val manufacturer: String,
    val architecture: String,
    val cpuCount: Int,
    val clusters: List<CpuCluster> = emptyList(),
    val supportedAbis: List<String> = emptyList()
)

@Serializable
data class GpuInfo(
    val vendor: GpuVendor,
    val renderer: String,
    val eglVendor: String = "",
    val eglVersion: String = "",
    val vulkanApiVersion: String = "",
    val vulkanMajor: Int = 0,
    val vulkanMinor: Int = 0,
    val vulkanPatch: Int = 0,
    val vulkanExtensions: List<String> = emptyList()
)

@Serializable
data class MemoryInfo(
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val recommendedVmRamMiB: Int
) {
    val totalRamGiB: Double get() = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
    val availableRamGiB: Double get() = availableRamBytes / (1024.0 * 1024.0 * 1024.0)
}

@Serializable
data class StorageInfo(
    val totalInternalBytes: Long,
    val availableInternalBytes: Long
) {
    val availableInternalGiB: Double get() = availableInternalBytes / (1024.0 * 1024.0 * 1024.0)
    val totalInternalGiB: Double get() = totalInternalBytes / (1024.0 * 1024.0 * 1024.0)
}

@Serializable
data class DisplayInfo(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Float,
    val supportedRefreshRates: List<Float> = emptyList()
)

@Serializable
data class AvfInfo(
    val apexPresent: Boolean,
    val frameworkClassPresent: Boolean,
    val pkvmEnabled: Boolean,
    val customVmSupported: Boolean,
    val blockedReason: String? = null
)

@Serializable
data class CameraDeviceProfile(
    val id: String,
    val facing: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFps: Int
)

@Serializable
data class AudioCapabilities(
    val aaudioSupported: Boolean,
    val lowLatencySupported: Boolean,
    val proAudioSupported: Boolean,
    val nativeSampleRateHz: Int,
    val framesPerBuffer: Int
)

@Serializable
data class DeviceProfile(
    val schemaVersion: Int = 1,
    val deviceModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val detectedAtEpochMs: Long,
    val soc: SocInfo,
    val gpu: GpuInfo,
    val memory: MemoryInfo,
    val storage: StorageInfo,
    val display: DisplayInfo,
    val avf: AvfInfo,
    val cameras: List<CameraDeviceProfile> = emptyList(),
    val audio: AudioCapabilities
)
