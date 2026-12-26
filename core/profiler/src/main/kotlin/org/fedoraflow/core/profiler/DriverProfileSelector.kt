package org.fedoraflow.core.profiler

import org.fedoraflow.core.model.AudioBridgeConfig
import org.fedoraflow.core.model.AvfInfo
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.GpuVendor
import org.fedoraflow.core.model.RuntimeMode

/**
 * Pure JVM deterministic mapper converting a [DeviceProfile] (and optional manual
 * [GpuStack] override) into a launch-ready [DriverManifest].
 */
object DriverProfileSelector {
    const val MIN_VM_RAM_MIB = 1024
    const val MAX_VM_RAM_MIB = 8192
    const val PULSE_DEFAULT_PORT = 4713
    const val PULSE_DEFAULT_SERVER = "tcp:127.0.0.1:4713"
    const val DEFAULT_XKB_CONFIG_ROOT = "/usr/share/X11/xkb"
    const val CONTAINER_ID = "proot-distro"
    const val SINK_AAUDIO = "module-aaudio-sink"
    const val SINK_SLES = "module-sles-sink"
    const val SOURCE_SLES = "module-sles-source"

    private val sunWordRegex = Regex("""\bsun\b""")

    /**
     * Computes 50% of host RAM in MiB, clamped to [[MIN_VM_RAM_MIB]..[MAX_VM_RAM_MIB]].
     */
    fun recommendVmRamMiB(totalRamBytes: Long): Int {
        if (totalRamBytes <= 0L) return MIN_VM_RAM_MIB
        val totalMiB = totalRamBytes / (1024L * 1024L)
        return (totalMiB / 2L)
            .coerceIn(MIN_VM_RAM_MIB.toLong(), MAX_VM_RAM_MIB.toLong())
            .toInt()
    }

    /**
     * Detects Qualcomm Snapdragon 8 Elite (SM8750) identifiers that restrict
     * unsigned custom AVF VMs in firmware.
     */
    fun detectSnapdragon8EliteReason(
        socModel: String,
        hardware: String,
        deviceModel: String
    ): String? {
        val combined = "$socModel $hardware $deviceModel".lowercase()
        val isSm8750 = combined.contains("sm8750") ||
            combined.contains("snapdragon 8 elite") ||
            combined.contains("snapdragon8elite") ||
            sunWordRegex.containsMatchIn(hardware.lowercase())
        return if (isSm8750) {
            "Qualcomm Snapdragon 8 Elite (SM8750) blocks unsigned custom AVF VMs in firmware; falling back to Universal PRoot."
        } else {
            null
        }
    }

    fun select(
        profile: DeviceProfile,
        gpuOverride: GpuStack? = null,
        xkbConfigRoot: String = DEFAULT_XKB_CONFIG_ROOT,
        legacyDrawing: Boolean = false,
        forceBgra: Boolean = false
    ): DriverManifest {
        val vmMemoryMiB = recommendVmRamMiB(profile.memory.totalRamBytes)
        val (runtimeMode, runtimeReason) = selectRuntimeMode(profile, vmMemoryMiB)
        val (gpuStack, gpuReason) = selectGpuStack(profile, gpuOverride)
        val preferredThreads = computePreferredThreads(profile)

        val envVars = linkedMapOf(
            "container" to CONTAINER_ID,
            "PULSE_SERVER" to PULSE_DEFAULT_SERVER,
            "XKB_CONFIG_ROOT" to xkbConfigRoot,
            "DISPLAY" to ":0",
            "XDG_SESSION_TYPE" to "x11",
            "GDK_BACKEND" to "x11",
            "QT_QPA_PLATFORM" to "xcb",
            "ELECTRON_DISABLE_SANDBOX" to "1",
            "QTWEBENGINE_DISABLE_SANDBOX" to "1",
            "CHROMIUM_FLAGS" to "--no-sandbox --disable-dev-shm-usage",
            "CHROME_EXTRA_ARGS" to "--no-sandbox --disable-dev-shm-usage"
        )

        when (gpuStack) {
            GpuStack.TURNIP_ZINK -> {
                envVars["GALLIUM_DRIVER"] = "zink"
                envVars["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
                envVars["LIBGL_ALWAYS_SOFTWARE"] = "0"
                envVars["TU_DEBUG"] = "noconform"
                envVars["MESA_VK_WSI_PRESENT_MODE"] = "mailbox"
            }

            GpuStack.VIRGL_ANGLE -> {
                envVars["GALLIUM_DRIVER"] = "virpipe"
                envVars["LIBGL_ALWAYS_SOFTWARE"] = "0"
                envVars["ANGLE_DEFAULT_PLATFORM"] = "vulkan"
                envVars["LIBGL_DRI3_DISABLE"] = "1"
            }

            GpuStack.LLVMPIPE -> {
                envVars["GALLIUM_DRIVER"] = "llvmpipe"
                envVars["MESA_LOADER_DRIVER_OVERRIDE"] = "llvmpipe"
                envVars["LIBGL_ALWAYS_SOFTWARE"] = "1"
                envVars["LP_NUM_THREADS"] = preferredThreads.toString()
                envVars["LIBGL_DRI3_DISABLE"] = "1"
            }
        }

        val x11Args = buildList {
            add(":0")
            add("-nolisten")
            add("tcp")
            add("-dpi")
            add(profile.display.densityDpi.coerceIn(96, 640).toString())
            if (legacyDrawing) add("-legacy-drawing")
            if (forceBgra) add("-force-bgra")
        }

        val sinkModule = if (profile.audio.aaudioSupported) SINK_AAUDIO else SINK_SLES
        val audioConfig = AudioBridgeConfig(
            pulseServer = PULSE_DEFAULT_SERVER,
            port = PULSE_DEFAULT_PORT,
            sinkModule = sinkModule,
            sourceModule = SOURCE_SLES,
            sampleRateHz = profile.audio.nativeSampleRateHz.takeIf { it > 0 } ?: 48000,
            framesPerBuffer = profile.audio.framesPerBuffer.takeIf { it > 0 } ?: 256
        )

        return DriverManifest(
            schemaVersion = 1,
            runtimeMode = runtimeMode,
            runtimeReason = runtimeReason,
            gpuStack = gpuStack,
            gpuReason = gpuReason,
            preferredThreads = preferredThreads,
            envVars = envVars,
            x11Args = x11Args,
            audioConfig = audioConfig,
            vmMemoryMiB = vmMemoryMiB,
            vmCpuTopology = "match_host",
            chromiumSandboxDisabled = true,
            fallbackAllowed = true
        )
    }

    private fun selectRuntimeMode(
        profile: DeviceProfile,
        vmMemoryMiB: Int
    ): Pair<RuntimeMode, String> {
        val eliteReason = detectSnapdragon8EliteReason(
            socModel = profile.soc.model,
            hardware = profile.soc.hardware,
            deviceModel = profile.deviceModel
        )
        if (eliteReason != null) {
            return RuntimeMode.PROOT to eliteReason
        }

        val avf = profile.avf
        val blockedReason = avf.blockedReason
        if (!blockedReason.isNullOrBlank()) {
            return RuntimeMode.PROOT to blockedReason
        }

        return if (avf.apexPresent && avf.frameworkClassPresent && avf.pkvmEnabled && avf.customVmSupported) {
            RuntimeMode.AVF_VM to "AVF/pKVM custom VM enabled ($vmMemoryMiB MiB RAM, match_host CPU topology)."
        } else {
            RuntimeMode.PROOT to buildAvfFallbackReason(avf)
        }
    }

    private fun buildAvfFallbackReason(avf: AvfInfo): String = when {
        !avf.apexPresent ->
            "AVF APEX (/apex/com.android.virt) not detected; using Universal PRoot."

        !avf.frameworkClassPresent ->
            "Android VirtualMachineManager API unavailable; using Universal PRoot."

        !avf.pkvmEnabled ->
            "pKVM (/dev/kvm) unavailable or restricted by SELinux; using Universal PRoot."

        else ->
            "Custom unsigned AVF VM execution requires privileged access; using Universal PRoot."
    }

    private fun selectGpuStack(
        profile: DeviceProfile,
        override: GpuStack?
    ): Pair<GpuStack, String> {
        if (override != null) {
            return override to "Manual override selected: ${override.displayName} (detected ${profile.gpu.vendor})."
        }

        val rendererLabel = profile.gpu.renderer.ifBlank { profile.gpu.vendor.name }
        return when (profile.gpu.vendor) {
            GpuVendor.ADRENO -> {
                val vkNote = if (profile.gpu.vulkanMajor > 0) {
                    "Vulkan ${profile.gpu.vulkanMajor}.${profile.gpu.vulkanMinor}.${profile.gpu.vulkanPatch}"
                } else {
                    "Vulkan probe unavailable, watchdog fallback armed"
                }
                GpuStack.TURNIP_ZINK to "Qualcomm Adreno ($rendererLabel, $vkNote); using Mesa Turnip + Zink."
            }

            GpuVendor.MALI ->
                GpuStack.VIRGL_ANGLE to "ARM Mali ($rendererLabel); using VirGL + ANGLE over Vulkan."

            GpuVendor.POWERVR ->
                GpuStack.LLVMPIPE to "PowerVR ($rendererLabel) lacks upstream Turnip/Panfrost support; using multi-threaded LLVMpipe."

            GpuVendor.XCLIPSE ->
                GpuStack.LLVMPIPE to "Samsung Xclipse ($rendererLabel) uses experimental Linux drivers; defaulting to multi-threaded LLVMpipe."

            GpuVendor.UNKNOWN ->
                GpuStack.LLVMPIPE to "Unknown GPU vendor ($rendererLabel); defaulting to multi-threaded LLVMpipe."
        }
    }

    private fun computePreferredThreads(profile: DeviceProfile): Int {
        val totalCores = profile.soc.cpuCount.coerceAtLeast(1)
        val perfCores = profile.soc.clusters
            .filter { it.role == "BIG" || it.role == "PRIME" }
            .sumOf { it.coreIndices.size }
        val candidate = if (perfCores >= 2) {
            perfCores
        } else {
            (totalCores / 2).coerceAtLeast(1)
        }
        return candidate.coerceIn(1, minOf(totalCores, 8))
    }
}
