package org.fedoraflow.core.model

import kotlinx.serialization.Serializable

@Serializable
data class AudioBridgeConfig(
    val pulseServer: String = "tcp:127.0.0.1:4713",
    val port: Int = 4713,
    val sinkModule: String = "module-aaudio-sink",
    val sourceModule: String = "module-sles-source",
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 256
)

@Serializable
data class DriverManifest(
    val schemaVersion: Int = 1,
    val runtimeMode: RuntimeMode,
    val runtimeReason: String,
    val gpuStack: GpuStack,
    val gpuReason: String,
    val preferredThreads: Int,
    val envVars: Map<String, String>,
    val x11Args: List<String>,
    val audioConfig: AudioBridgeConfig,
    val vmMemoryMiB: Int,
    val vmCpuTopology: String = "match_host",
    val chromiumSandboxDisabled: Boolean = true,
    val fallbackAllowed: Boolean = true
)

@Serializable
enum class BridgeHealth {
    ACTIVE,
    STARTING,
    DEGRADED,
    STOPPED,
    ERROR
}

@Serializable
data class BridgeItemStatus(
    val name: String,
    val enabled: Boolean,
    val health: BridgeHealth,
    val detail: String,
    val endpoint: String? = null
)

@Serializable
data class BridgeTelemetry(
    val gpu: BridgeItemStatus = BridgeItemStatus(
        name = "GPU Acceleration",
        enabled = true,
        health = BridgeHealth.STOPPED,
        detail = "Awaiting launch"
    ),
    val audio: BridgeItemStatus = BridgeItemStatus(
        name = "Audio Bridge (PulseAudio/AAudio)",
        enabled = true,
        health = BridgeHealth.STOPPED,
        detail = "TCP 127.0.0.1:4713",
        endpoint = "tcp:127.0.0.1:4713"
    ),
    val camera: BridgeItemStatus = BridgeItemStatus(
        name = "Camera Bridge (CameraX MJPEG)",
        enabled = false,
        health = BridgeHealth.STOPPED,
        detail = "On-demand Unix socket",
        endpoint = "camera.sock"
    ),
    val notifications: BridgeItemStatus = BridgeItemStatus(
        name = "Notification Bridge (D-Bus)",
        enabled = true,
        health = BridgeHealth.STOPPED,
        detail = "org.freedesktop.Notifications",
        endpoint = "notify.sock"
    ),
    val clipboard: BridgeItemStatus = BridgeItemStatus(
        name = "Clipboard & Storage Sync",
        enabled = true,
        health = BridgeHealth.STOPPED,
        detail = "Bidirectional clipboard + Downloads/Documents"
    ),
    val phantomProcessWarning: String? = null
)

@Serializable
enum class InstallStage(val label: String, val fraction: Float) {
    IDLE("Ready to install", 0f),
    PROFILING("Scanning hardware identity", 0.08f),
    DOWNLOADING("Downloading Fedora ARM64 rootfs", 0.28f),
    VERIFYING("Verifying SHA-256 integrity", 0.45f),
    EXTRACTING("Extracting OCI container layers", 0.62f),
    CONFIGURING_DRIVERS("Applying GPU & PRoot/AVF manifest", 0.74f),
    BOOTSTRAPPING_DESKTOP("Installing desktop environment", 0.86f),
    STARTING_BRIDGES("Starting Audio, Camera & D-Bus bridges", 0.94f),
    LAUNCHING_DISPLAY("Launching embedded X11 compositor", 0.98f),
    RUNNING("FedoraFlow desktop active", 1f),
    FAILED("Setup failed", 0f)
}

@Serializable
data class FedoraSessionState(
    val stage: InstallStage = InstallStage.IDLE,
    val progress: Float = 0f,
    val statusMessage: String = "Tap Install & Launch Fedora to begin",
    val isInstalled: Boolean = false,
    val isRunning: Boolean = false,
    val selectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE4,
    val activeRuntimeMode: RuntimeMode = RuntimeMode.PROOT,
    val activeGpuStack: GpuStack = GpuStack.LLVMPIPE,
    val gpuOverride: GpuStack? = null,
    val errorDetail: String? = null,
    val logs: List<String> = emptyList()
)

@Serializable
data class FedoraReleaseAsset(
    val fedoraVersion: String,
    val name: String,
    val url: String,
    val mirrorUrls: List<String>,
    val sha256: String,
    val sizeBytes: Long,
    val format: String // "oci-tar-xz" or "rootfs-tar-xz"
)

object FedoraCatalog {
    /** Official signed Fedora 44 ARM64 Container Base image (verified from CHECKSUM). */
    val FEDORA_44_ARM64 = FedoraReleaseAsset(
        fedoraVersion = "44",
        name = "Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz",
        url = "https://dl.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz",
        mirrorUrls = listOf(
            "https://download.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz",
            "https://archives.fedoraproject.org/pub/fedora/linux/releases/44/Container/aarch64/images/Fedora-Container-Base-Generic-44-1.7.aarch64.oci.tar.xz"
        ),
        sha256 = "eca19542a48a8e39b84e869713a1fa2408cbcc578de26c25ae72e3334ef968c1",
        sizeBytes = 66_049_080L,
        format = "oci-tar-xz"
    )

    /** Official signed Fedora 43 ARM64 fallback image (verified from CHECKSUM). */
    val FEDORA_43_ARM64 = FedoraReleaseAsset(
        fedoraVersion = "43",
        name = "Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz",
        url = "https://dl.fedoraproject.org/pub/fedora/linux/releases/43/Container/aarch64/images/Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz",
        mirrorUrls = listOf(
            "https://download.fedoraproject.org/pub/fedora/linux/releases/43/Container/aarch64/images/Fedora-Container-Base-Generic-43-1.6.aarch64.oci.tar.xz"
        ),
        sha256 = "4ed4118b06b2c05c94f39b7abf173d1f042cdc40ae5e1f1b16b38e4128d61db0",
        sizeBytes = 65_936_860L,
        format = "oci-tar-xz"
    )
}
