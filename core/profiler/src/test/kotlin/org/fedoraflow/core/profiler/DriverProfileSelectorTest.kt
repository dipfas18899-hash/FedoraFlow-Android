package org.fedoraflow.core.profiler

import org.fedoraflow.core.model.AudioCapabilities
import org.fedoraflow.core.model.AvfInfo
import org.fedoraflow.core.model.CpuCluster
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DisplayInfo
import org.fedoraflow.core.model.GpuInfo
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.GpuVendor
import org.fedoraflow.core.model.MemoryInfo
import org.fedoraflow.core.model.RuntimeMode
import org.fedoraflow.core.model.SocInfo
import org.fedoraflow.core.model.StorageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverProfileSelectorTest {

    private fun baseProfile(
        gpuVendor: GpuVendor = GpuVendor.ADRENO,
        renderer: String = "Adreno (TM) 750",
        vulkanMajor: Int = 1,
        vulkanMinor: Int = 3,
        vulkanPatch: Int = 280,
        socModel: String = "SM8650",
        hardware: String = "pineapple",
        deviceModel: String = "Reference Phone",
        totalRamBytes: Long = 12L * GIB,
        aaudioSupported: Boolean = true,
        avf: AvfInfo = AvfInfo(
            apexPresent = true,
            frameworkClassPresent = true,
            pkvmEnabled = false,
            customVmSupported = false,
            blockedReason = null
        )
    ): DeviceProfile = DeviceProfile(
        schemaVersion = 1,
        deviceModel = deviceModel,
        androidRelease = "15",
        sdkInt = 35,
        detectedAtEpochMs = 1_760_000_000_000L,
        soc = SocInfo(
            model = socModel,
            hardware = hardware,
            manufacturer = "Qualcomm",
            architecture = "aarch64",
            cpuCount = 8,
            clusters = listOf(
                CpuCluster(listOf(0, 1), "LITTLE", 307, 2265),
                CpuCluster(listOf(2, 3, 4, 5, 6), "BIG", 499, 3148),
                CpuCluster(listOf(7), "PRIME", 672, 3302)
            ),
            supportedAbis = listOf("arm64-v8a")
        ),
        gpu = GpuInfo(
            vendor = gpuVendor,
            renderer = renderer,
            eglVendor = "Qualcomm",
            eglVersion = "1.5",
            vulkanApiVersion = "$vulkanMajor.$vulkanMinor.$vulkanPatch",
            vulkanMajor = vulkanMajor,
            vulkanMinor = vulkanMinor,
            vulkanPatch = vulkanPatch
        ),
        memory = MemoryInfo(
            totalRamBytes = totalRamBytes,
            availableRamBytes = totalRamBytes / 2,
            recommendedVmRamMiB = DriverProfileSelector.recommendVmRamMiB(totalRamBytes)
        ),
        storage = StorageInfo(
            totalInternalBytes = 256L * GIB,
            availableInternalBytes = 128L * GIB
        ),
        display = DisplayInfo(
            widthPx = 2800,
            heightPx = 1752,
            densityDpi = 420,
            refreshRateHz = 120f,
            supportedRefreshRates = listOf(120f, 90f, 60f)
        ),
        avf = avf,
        audio = AudioCapabilities(
            aaudioSupported = aaudioSupported,
            lowLatencySupported = true,
            proAudioSupported = false,
            nativeSampleRateHz = 48000,
            framesPerBuffer = 192
        )
    )

    @Test
    fun adrenoSelectsTurnipZinkAndCommonEnv() {
        val manifest = DriverProfileSelector.select(baseProfile(gpuVendor = GpuVendor.ADRENO))

        assertEquals(GpuStack.TURNIP_ZINK, manifest.gpuStack)
        assertEquals("zink", manifest.envVars["GALLIUM_DRIVER"])
        assertEquals("zink", manifest.envVars["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("0", manifest.envVars["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("proot-distro", manifest.envVars["container"])
        assertEquals("tcp:127.0.0.1:4713", manifest.envVars["PULSE_SERVER"])
        assertEquals("/usr/share/X11/xkb", manifest.envVars["XKB_CONFIG_ROOT"])
        assertTrue(manifest.envVars["CHROMIUM_FLAGS"].orEmpty().contains("--no-sandbox"))
        assertTrue(manifest.chromiumSandboxDisabled)
        assertTrue(manifest.fallbackAllowed)
    }

    @Test
    fun maliSelectsVirglAngle() {
        val manifest = DriverProfileSelector.select(
            baseProfile(gpuVendor = GpuVendor.MALI, renderer = "Mali-G720 Immortalis")
        )

        assertEquals(GpuStack.VIRGL_ANGLE, manifest.gpuStack)
        assertEquals("virpipe", manifest.envVars["GALLIUM_DRIVER"])
        assertEquals("vulkan", manifest.envVars["ANGLE_DEFAULT_PLATFORM"])
        assertEquals("1", manifest.envVars["LIBGL_DRI3_DISABLE"])
    }

    @Test
    fun powerVrXclipseAndUnknownSelectLlvmPipe() {
        val vendors = listOf(
            GpuVendor.POWERVR to "PowerVR BXM-8-256",
            GpuVendor.XCLIPSE to "Samsung Xclipse 940",
            GpuVendor.UNKNOWN to "Mystery GPU"
        )
        for ((vendor, renderer) in vendors) {
            val manifest = DriverProfileSelector.select(
                baseProfile(gpuVendor = vendor, renderer = renderer)
            )
            assertEquals("Expected LLVMpipe for $vendor", GpuStack.LLVMPIPE, manifest.gpuStack)
            assertEquals("llvmpipe", manifest.envVars["GALLIUM_DRIVER"])
            assertEquals("1", manifest.envVars["LIBGL_ALWAYS_SOFTWARE"])
            assertEquals(manifest.preferredThreads.toString(), manifest.envVars["LP_NUM_THREADS"])
            assertTrue(manifest.preferredThreads >= 1)
        }
    }

    @Test
    fun avfEnabledSelectsAvfVmMode() {
        val manifest = DriverProfileSelector.select(
            baseProfile(
                avf = AvfInfo(
                    apexPresent = true,
                    frameworkClassPresent = true,
                    pkvmEnabled = true,
                    customVmSupported = true,
                    blockedReason = null
                )
            )
        )

        assertEquals(RuntimeMode.AVF_VM, manifest.runtimeMode)
        assertEquals("match_host", manifest.vmCpuTopology)
        assertEquals(6144, manifest.vmMemoryMiB)
    }

    @Test
    fun snapdragon8EliteBlocksUnsignedAvfVm() {
        val manifest = DriverProfileSelector.select(
            baseProfile(
                socModel = "SM8750-AB",
                hardware = "sun",
                deviceModel = "Snapdragon 8 Elite Flagship",
                avf = AvfInfo(
                    apexPresent = true,
                    frameworkClassPresent = true,
                    pkvmEnabled = true,
                    customVmSupported = true,
                    blockedReason = null
                )
            )
        )

        assertEquals(RuntimeMode.PROOT, manifest.runtimeMode)
        assertTrue(manifest.runtimeReason.contains("Snapdragon 8 Elite", ignoreCase = true))
        assertTrue(manifest.runtimeReason.contains("unsigned", ignoreCase = true))
    }

    @Test
    fun vmRamClampingFollowsHalfHostLimits() {
        assertEquals(1024, DriverProfileSelector.recommendVmRamMiB(0L))
        assertEquals(1024, DriverProfileSelector.recommendVmRamMiB(1L * GIB))
        assertEquals(1024, DriverProfileSelector.recommendVmRamMiB(2L * GIB))
        assertEquals(2048, DriverProfileSelector.recommendVmRamMiB(4L * GIB))
        assertEquals(4096, DriverProfileSelector.recommendVmRamMiB(8L * GIB))
        assertEquals(6144, DriverProfileSelector.recommendVmRamMiB(12L * GIB))
        assertEquals(8192, DriverProfileSelector.recommendVmRamMiB(16L * GIB))
        assertEquals(8192, DriverProfileSelector.recommendVmRamMiB(24L * GIB))
        assertEquals(8192, DriverProfileSelector.recommendVmRamMiB(32L * GIB))
    }

    @Test
    fun manualGpuOverrideSwitchesStack() {
        val overriddenToSoftware = DriverProfileSelector.select(
            profile = baseProfile(gpuVendor = GpuVendor.ADRENO),
            gpuOverride = GpuStack.LLVMPIPE
        )
        assertEquals(GpuStack.LLVMPIPE, overriddenToSoftware.gpuStack)
        assertEquals("1", overriddenToSoftware.envVars["LIBGL_ALWAYS_SOFTWARE"])
        assertTrue(overriddenToSoftware.gpuReason.contains("override", ignoreCase = true))

        val overriddenToTurnip = DriverProfileSelector.select(
            profile = baseProfile(gpuVendor = GpuVendor.UNKNOWN, renderer = "Unknown"),
            gpuOverride = GpuStack.TURNIP_ZINK
        )
        assertEquals(GpuStack.TURNIP_ZINK, overriddenToTurnip.gpuStack)
        assertEquals("zink", overriddenToTurnip.envVars["GALLIUM_DRIVER"])
    }

    @Test
    fun audioSinkFallsBackFromAAudioToOpenSl() {
        val aaudioManifest = DriverProfileSelector.select(baseProfile(aaudioSupported = true))
        assertEquals("module-aaudio-sink", aaudioManifest.audioConfig.sinkModule)
        assertEquals("module-sles-source", aaudioManifest.audioConfig.sourceModule)
        assertEquals(48000, aaudioManifest.audioConfig.sampleRateHz)
        assertEquals(192, aaudioManifest.audioConfig.framesPerBuffer)

        val slesManifest = DriverProfileSelector.select(baseProfile(aaudioSupported = false))
        assertEquals("module-sles-sink", slesManifest.audioConfig.sinkModule)
        assertEquals("tcp:127.0.0.1:4713", slesManifest.audioConfig.pulseServer)
    }

    @Test
    fun x11ArgsIncludeOptionalFallbackFlags() {
        val manifest = DriverProfileSelector.select(
            profile = baseProfile(gpuVendor = GpuVendor.POWERVR),
            legacyDrawing = true,
            forceBgra = true
        )
        assertTrue(manifest.x11Args.contains(":0"))
        assertTrue(manifest.x11Args.contains("-dpi"))
        assertTrue(manifest.x11Args.contains("420"))
        assertTrue(manifest.x11Args.contains("-legacy-drawing"))
        assertTrue(manifest.x11Args.contains("-force-bgra"))
    }

    private companion object {
        const val GIB = 1024L * 1024L * 1024L
    }
}
