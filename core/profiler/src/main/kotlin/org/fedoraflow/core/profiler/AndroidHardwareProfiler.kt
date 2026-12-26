package org.fedoraflow.core.profiler

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.StatFs
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import org.fedoraflow.core.model.AudioCapabilities
import org.fedoraflow.core.model.AvfInfo
import org.fedoraflow.core.model.CameraDeviceProfile
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DisplayInfo
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuInfo
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.MemoryInfo
import org.fedoraflow.core.model.SocInfo
import org.fedoraflow.core.model.StorageInfo
import java.io.File

/**
 * Combines native JNI probes ([NativeHardwareBridge]) with Android framework APIs
 * to produce and persist `device_profile.json` and `driver_manifest.json` under
 * `context.filesDir/config/`.
 */
class AndroidHardwareProfiler(
    private val context: Context
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val configDir: File
        get() = File(context.filesDir, CONFIG_DIR_NAME)

    val deviceProfileFile: File
        get() = File(configDir, DEVICE_PROFILE_FILE)

    val driverManifestFile: File
        get() = File(configDir, DRIVER_MANIFEST_FILE)

    suspend fun profileAndPersist(
        gpuOverride: GpuStack? = null
    ): Pair<DeviceProfile, DriverManifest> = withContext(Dispatchers.IO) {
        val deviceProfile = profile()
        val manifest = DriverProfileSelector.select(deviceProfile, gpuOverride = gpuOverride)
        persistProfile(deviceProfile)
        persistManifest(manifest)
        deviceProfile to manifest
    }

    fun profile(): DeviceProfile {
        val soc = probeSoc()
        val gpu = probeGpu()
        val (memory, storage) = probeMemoryAndStorage()
        val display = probeDisplay()
        val avf = probeAvf(soc)
        val cameras = probeCameras()
        val audio = probeAudio()

        return DeviceProfile(
            schemaVersion = 1,
            deviceModel = Build.MODEL.orEmpty().ifBlank { "Android Device" },
            androidRelease = Build.VERSION.RELEASE.orEmpty().ifBlank { "unknown" },
            sdkInt = Build.VERSION.SDK_INT,
            detectedAtEpochMs = System.currentTimeMillis(),
            soc = soc,
            gpu = gpu,
            memory = memory,
            storage = storage,
            display = display,
            avf = avf,
            cameras = cameras,
            audio = audio
        )
    }

    fun loadCachedProfile(): DeviceProfile? = runCatching {
        if (!deviceProfileFile.isFile) return null
        json.decodeFromString<DeviceProfile>(deviceProfileFile.readText())
    }.getOrNull()

    fun loadCachedManifest(): DriverManifest? = runCatching {
        if (!driverManifestFile.isFile) return null
        json.decodeFromString<DriverManifest>(driverManifestFile.readText())
    }.getOrNull()

    fun persistProfile(profile: DeviceProfile): File =
        writeAtomically(deviceProfileFile, json.encodeToString(profile))

    fun persistManifest(manifest: DriverManifest): File =
        writeAtomically(driverManifestFile, json.encodeToString(manifest))

    private fun probeSoc(): SocInfo {
        val nativeTopology = NativeHardwareBridge.readCpuTopologyJson()
            ?.let(CpuInfoParser::parseNativeCpuTopologyJson)

        val fallbackCpuInfo = if (nativeTopology == null) {
            runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        } else {
            ""
        }
        val info = nativeTopology?.info ?: CpuInfoParser.parseCpuInfoText(fallbackCpuInfo)
        val hardware = info.hardware.ifBlank { Build.HARDWARE.orEmpty() }
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && !it.equals(Build.UNKNOWN, ignoreCase = true) }
        } else {
            null
        } ?: info.modelName.ifBlank { hardware.ifBlank { Build.MODEL.orEmpty() } }

        val socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.takeIf {
                it.isNotBlank() && !it.equals(Build.UNKNOWN, ignoreCase = true)
            }
        } else {
            null
        } ?: Build.MANUFACTURER.orEmpty()

        val supportedAbis = Build.SUPPORTED_ABIS.toList()
        val architecture = info.architecture.ifBlank {
            supportedAbis.firstOrNull().orEmpty().ifBlank { System.getProperty("os.arch").orEmpty() }
        }
        val cpuCount = maxOf(
            nativeTopology?.configuredCpuCount ?: 0,
            info.processorCount,
            Runtime.getRuntime().availableProcessors()
        ).coerceAtLeast(1)

        val clusters = nativeTopology?.clusters
            ?: CpuInfoParser.buildClusters(fallbackCpuInfo, emptyMap())

        return SocInfo(
            model = socModel,
            hardware = hardware,
            manufacturer = socManufacturer,
            architecture = architecture,
            cpuCount = cpuCount,
            clusters = clusters,
            supportedAbis = supportedAbis
        )
    }

    private fun probeGpu(): GpuInfo {
        val eglObj = NativeHardwareBridge.queryEglJson()?.let(::parseJsonObject)
        val vkObj = NativeHardwareBridge.queryVulkanJson()?.let(::parseJsonObject)

        val eglVendor = eglObj.stringOrEmpty("eglVendor")
        val eglVersion = eglObj.stringOrEmpty("eglVersion")
        val glRenderer = eglObj.stringOrEmpty("glRenderer")
        val glVendor = eglObj.stringOrEmpty("glVendor")

        val vkAvailable = vkObj.booleanOrFalse("available")
        val vkMajor = vkObj.intOrZero("major")
        val vkMinor = vkObj.intOrZero("minor")
        val vkPatch = vkObj.intOrZero("patch")
        val vkVendorId = vkObj.intOrZero("vendorId")
        val vkDeviceName = vkObj.stringOrEmpty("deviceName")
        val vkApiVersion = vkObj.stringOrEmpty("apiVersion").ifBlank {
            if (vkAvailable && vkMajor > 0) "$vkMajor.$vkMinor.$vkPatch" else ""
        }
        val vkExtensions = (vkObj?.get("extensions") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()

        val renderer = glRenderer.ifBlank { vkDeviceName }
        val vendor = GpuVendorClassifier.classify(
            vendorId = vkVendorId,
            renderer = renderer,
            eglVendor = "$eglVendor $glVendor"
        )

        return GpuInfo(
            vendor = vendor,
            renderer = renderer,
            eglVendor = eglVendor,
            eglVersion = eglVersion,
            vulkanApiVersion = vkApiVersion,
            vulkanMajor = vkMajor,
            vulkanMinor = vkMinor,
            vulkanPatch = vkPatch,
            vulkanExtensions = vkExtensions
        )
    }

    private fun probeMemoryAndStorage(): Pair<MemoryInfo, StorageInfo> {
        val nativeObj = NativeHardwareBridge
            .queryMemoryAndStorageJson(context.filesDir.absolutePath)
            ?.let(::parseJsonObject)

        var totalRamBytes = nativeObj.longOrZero("totalRamBytes")
        var availableRamBytes = nativeObj.longOrZero("availableRamBytes")
        if (totalRamBytes <= 0L) {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            val memInfo = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            totalRamBytes = memInfo.totalMem.coerceAtLeast(0L)
            availableRamBytes = memInfo.availMem.coerceAtLeast(0L)
        }

        var totalStorageBytes = nativeObj.longOrZero("totalStorageBytes")
        var availableStorageBytes = nativeObj.longOrZero("availableStorageBytes")
        if (totalStorageBytes <= 0L) {
            runCatching {
                val statFs = StatFs(context.filesDir.absolutePath)
                totalStorageBytes = statFs.totalBytes
                availableStorageBytes = statFs.availableBytes
            }
        }

        val memory = MemoryInfo(
            totalRamBytes = totalRamBytes,
            availableRamBytes = availableRamBytes,
            recommendedVmRamMiB = DriverProfileSelector.recommendVmRamMiB(totalRamBytes)
        )
        val storage = StorageInfo(
            totalInternalBytes = totalStorageBytes,
            availableInternalBytes = availableStorageBytes
        )
        return memory to storage
    }

    private fun probeDisplay(): DisplayInfo {
        val windowManager = context.getSystemService(WindowManager::class.java)
        val displayManager = context.getSystemService(DisplayManager::class.java)
        val metrics = context.resources.displayMetrics

        val (widthPx, heightPx) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            metrics.widthPixels to metrics.heightPixels
        }

        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val currentRefreshRate = defaultDisplay?.mode?.refreshRate ?: 60f
        val supportedRates = defaultDisplay?.supportedModes
            ?.map { it.refreshRate }
            ?.distinct()
            ?.sortedDescending()
            .orEmpty()
            .ifEmpty { listOf(currentRefreshRate) }

        return DisplayInfo(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = metrics.densityDpi,
            refreshRateHz = currentRefreshRate,
            supportedRefreshRates = supportedRates
        )
    }

    private fun probeAvf(soc: SocInfo): AvfInfo {
        val nativeObj = NativeHardwareBridge.queryAvfAndKvmJson()?.let(::parseJsonObject)
        val apexPresent = nativeObj?.booleanOrFalse("apexPresent")
            ?: File("/apex/com.android.virt").exists()
        val kvmReadable = nativeObj.booleanOrFalse("kvmReadable")
        val kvmStatus = nativeObj.stringOrEmpty("kvmStatus")

        val reflectionResult = probeVirtualMachineManager()
        val frameworkClassPresent = reflectionResult.classPresent
        val pkvmEnabled = kvmReadable || reflectionResult.protectedVmSupported

        val eliteReason = DriverProfileSelector.detectSnapdragon8EliteReason(
            socModel = soc.model,
            hardware = soc.hardware,
            deviceModel = Build.MODEL.orEmpty()
        )

        val hasCustomVmPerm =
            context.checkSelfPermission(PERMISSION_USE_CUSTOM_VM) == PackageManager.PERMISSION_GRANTED

        val customVmSupported = eliteReason == null &&
            apexPresent &&
            frameworkClassPresent &&
            pkvmEnabled &&
            reflectionResult.nonProtectedVmSupported &&
            hasCustomVmPerm

        val blockedReason = when {
            eliteReason != null -> eliteReason
            !apexPresent -> "AVF APEX (/apex/com.android.virt) not present on this device."
            !frameworkClassPresent -> "VirtualMachineManager API unavailable on Android ${Build.VERSION.RELEASE}."
            !pkvmEnabled && kvmStatus == "selinux_denied" ->
                "pKVM (/dev/kvm) access restricted by SELinux for standard apps; Shizuku/ADB or PRoot required."
            !pkvmEnabled -> "pKVM (/dev/kvm) unavailable on this kernel/firmware."
            !hasCustomVmPerm ->
                "Standard apps lack privileged android.permission.USE_CUSTOM_VIRTUAL_MACHINE; use Shizuku/ADB shell or Universal PRoot."
            !reflectionResult.nonProtectedVmSupported ->
                "Device firmware reports custom non-protected AVF VMs unsupported."
            else -> null
        }

        return AvfInfo(
            apexPresent = apexPresent,
            frameworkClassPresent = frameworkClassPresent,
            pkvmEnabled = pkvmEnabled,
            customVmSupported = customVmSupported,
            blockedReason = blockedReason
        )
    }

    private fun probeVirtualMachineManager(): VmManagerReflectionResult {
        val vmClass = runCatching {
            Class.forName(VMM_CLASS_NAME)
        }.getOrNull() ?: return VmManagerReflectionResult(classPresent = false)

        val manager = runCatching {
            context.getSystemService(vmClass)
        }.getOrNull() ?: return VmManagerReflectionResult(classPresent = true)

        val capabilities = runCatching {
            val method = vmClass.getMethod("getCapabilities")
            (method.invoke(manager) as? Int) ?: 0
        }.getOrDefault(0)

        val protectedSupported = (capabilities and CAPABILITY_PROTECTED_VM) != 0
        val nonProtectedSupported = (capabilities and CAPABILITY_NON_PROTECTED_VM) != 0

        return VmManagerReflectionResult(
            classPresent = true,
            protectedVmSupported = protectedSupported,
            nonProtectedVmSupported = nonProtectedSupported
        )
    }

    private fun probeCameras(): List<CameraDeviceProfile> {
        val cameraManager = context.getSystemService(CameraManager::class.java) ?: return emptyList()
        val ids = runCatching { cameraManager.cameraIdList }.getOrNull() ?: return emptyList()

        return ids.mapNotNull { id ->
            runCatching {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
                    ?.takeIf { it.isNotEmpty() }
                    ?: map?.getOutputSizes(ImageFormat.JPEG)
                val largest = sizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }

                val maxFps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.maxOfOrNull { it.upper }
                    ?: 30

                CameraDeviceProfile(
                    id = id,
                    facing = facing,
                    maxWidth = largest?.width ?: 0,
                    maxHeight = largest?.height ?: 0,
                    maxFps = maxFps
                )
            }.getOrNull()
        }
    }

    private fun probeAudio(): AudioCapabilities {
        val audioManager = context.getSystemService(AudioManager::class.java)
        val packageManager = context.packageManager

        val nativeSampleRateHz = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 48000

        val framesPerBuffer = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 256

        val lowLatencySupported = packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)
        val proAudioSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_PRO)

        val nativeAudioObj = NativeHardwareBridge.queryAAudioJson()?.let(::parseJsonObject)
        val aaudioSupported = nativeAudioObj?.booleanOrFalse("supported") ?: false

        return AudioCapabilities(
            aaudioSupported = aaudioSupported,
            lowLatencySupported = lowLatencySupported,
            proAudioSupported = proAudioSupported,
            nativeSampleRateHz = nativeSampleRateHz,
            framesPerBuffer = framesPerBuffer
        )
    }

    private fun writeAtomically(target: File, content: String): File {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(content)
        if (!temp.renameTo(target)) {
            target.writeText(content)
            temp.delete()
        }
        return target
    }

    private fun parseJsonObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonObject?.stringOrEmpty(key: String): String =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject?.intOrZero(key: String): Int =
        (this?.get(key) as? JsonPrimitive)?.intOrNull ?: 0

    private fun JsonObject?.longOrZero(key: String): Long =
        (this?.get(key) as? JsonPrimitive)?.longOrNull ?: 0L

    private fun JsonObject?.booleanOrFalse(key: String): Boolean =
        (this?.get(key) as? JsonPrimitive)?.booleanOrNull ?: false

    private data class VmManagerReflectionResult(
        val classPresent: Boolean,
        val protectedVmSupported: Boolean = false,
        val nonProtectedVmSupported: Boolean = false
    )

    companion object {
        const val CONFIG_DIR_NAME = "config"
        const val DEVICE_PROFILE_FILE = "device_profile.json"
        const val DRIVER_MANIFEST_FILE = "driver_manifest.json"

        private const val VMM_CLASS_NAME = "android.system.virtualmachine.VirtualMachineManager"
        private const val PERMISSION_USE_CUSTOM_VM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"
        private const val CAPABILITY_PROTECTED_VM = 1
        private const val CAPABILITY_NON_PROTECTED_VM = 2
    }
}
