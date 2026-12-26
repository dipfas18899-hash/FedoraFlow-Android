package org.fedoraflow.core.profiler

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.fedoraflow.core.model.AudioCapabilities
import org.fedoraflow.core.model.AvfInfo
import org.fedoraflow.core.model.CameraDeviceProfile
import org.fedoraflow.core.model.CpuCluster
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DisplayInfo
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuInfo
import org.fedoraflow.core.model.GpuVendor
import org.fedoraflow.core.model.MemoryInfo
import org.fedoraflow.core.model.SocInfo
import org.fedoraflow.core.model.StorageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CpuInfoParserTest {

    private val flagshipCpuInfo = """
        processor	: 0
        BogoMIPS	: 38.40
        Features	: fp asimd evtstrm aes pmull sha1 sha2 crc32
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU variant	: 0x0
        CPU part	: 0xd80
        processor	: 1
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd80
        processor	: 2
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd81
        processor	: 3
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd81
        processor	: 4
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd81
        processor	: 5
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd81
        processor	: 6
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd81
        processor	: 7
        CPU implementer	: 0x41
        CPU architecture: 8
        CPU part	: 0xd82
        Hardware	: Qualcomm Technologies, Inc SM8650
    """.trimIndent()

    @Test
    fun parsesTriClusterFlagshipArm64Topology() {
        val freqMap = mapOf(
            0 to CpuFreqRange(minMhz = 307, maxMhz = 2265, coreSiblings = "0-7"),
            1 to CpuFreqRange(minMhz = 307, maxMhz = 2265, coreSiblings = "0-7"),
            2 to CpuFreqRange(minMhz = 499, maxMhz = 3148, coreSiblings = "0-7"),
            3 to CpuFreqRange(minMhz = 499, maxMhz = 3148, coreSiblings = "0-7"),
            4 to CpuFreqRange(minMhz = 499, maxMhz = 3148, coreSiblings = "0-7"),
            5 to CpuFreqRange(minMhz = 499, maxMhz = 2956, coreSiblings = "0-7"),
            6 to CpuFreqRange(minMhz = 499, maxMhz = 2956, coreSiblings = "0-7"),
            7 to CpuFreqRange(minMhz = 672, maxMhz = 3302, coreSiblings = "0-7")
        )

        val info = CpuInfoParser.parseCpuInfoText(flagshipCpuInfo)
        assertEquals(8, info.processorCount)
        assertEquals("8", info.architecture)
        assertEquals("Qualcomm Technologies, Inc SM8650", info.hardware)

        val clusters = CpuInfoParser.buildClusters(flagshipCpuInfo, freqMap)
        assertEquals(4, clusters.size)

        assertEquals("LITTLE", clusters[0].role)
        assertEquals(listOf(0, 1), clusters[0].coreIndices)
        assertEquals(2265, clusters[0].maxMhz)

        assertEquals("BIG", clusters[1].role)
        assertEquals(listOf(5, 6), clusters[1].coreIndices)

        assertEquals("BIG", clusters[2].role)
        assertEquals(listOf(2, 3, 4), clusters[2].coreIndices)

        assertEquals("PRIME", clusters[3].role)
        assertEquals(listOf(7), clusters[3].coreIndices)
        assertEquals(3302, clusters[3].maxMhz)
    }

    @Test
    fun parsesBigLittleTwoTierTopology() {
        val cpuInfo = (0..7).joinToString("\n") { "processor : $it\nCPU architecture: 8" }
        val freqMap = (0..3).associateWith { CpuFreqRange.fromKhz(300_000, 1_804_800) } +
            (4..7).associateWith { CpuFreqRange.fromKhz(710_400, 2_803_200) }

        val clusters = CpuInfoParser.buildClusters(cpuInfo, freqMap)
        assertEquals(2, clusters.size)
        assertEquals("LITTLE", clusters[0].role)
        assertEquals(listOf(0, 1, 2, 3), clusters[0].coreIndices)
        assertEquals(1805, clusters[0].maxMhz)

        assertEquals("BIG", clusters[1].role)
        assertEquals(listOf(4, 5, 6, 7), clusters[1].coreIndices)
        assertEquals(2803, clusters[1].maxMhz)
    }

    @Test
    fun parsesCpuListSyntax() {
        assertEquals(listOf(0, 1, 2, 3), CpuInfoParser.parseCpuList("0-3"))
        assertEquals(listOf(4, 5, 6, 7), CpuInfoParser.parseCpuList("4-6,7"))
        assertEquals(listOf(0, 2, 3, 7), CpuInfoParser.parseCpuList("7,2-3,0,bad,9-5"))
        assertEquals(emptyList<Int>(), CpuInfoParser.parseCpuList("   "))
    }

    @Test
    fun parsesNativeCpuTopologyJson() {
        val nativeJson = """
            {
              "cpuCountConfigured": 4,
              "rawCpuInfo": "processor : 0\nprocessor : 1\nprocessor : 2\nprocessor : 3\nHardware : TestSoC\n",
              "cores": [
                {"index":0,"minFreqKhz":400000,"maxFreqKhz":1800000,"coreSiblings":"0-3","relatedCpus":"0 1"},
                {"index":1,"minFreqKhz":400000,"maxFreqKhz":1800000,"coreSiblings":"0-3","relatedCpus":"0 1"},
                {"index":2,"minFreqKhz":700000,"maxFreqKhz":2600000,"coreSiblings":"0-3","relatedCpus":"2 3"},
                {"index":3,"minFreqKhz":700000,"maxFreqKhz":2600000,"coreSiblings":"0-3","relatedCpus":"2 3"}
              ]
            }
        """.trimIndent()

        val topology = CpuInfoParser.parseNativeCpuTopologyJson(nativeJson)
        assertNotNull(topology)
        assertEquals("TestSoC", topology!!.info.hardware)
        assertEquals(4, topology.configuredCpuCount)
        assertEquals(2, topology.clusters.size)
        assertEquals("LITTLE", topology.clusters[0].role)
        assertEquals("BIG", topology.clusters[1].role)
    }

    @Test
    fun classifiesGpuVendorsByVendorIdAndRendererStrings() {
        assertEquals(GpuVendor.ADRENO, GpuVendorClassifier.classify(vendorId = 0x5143))
        assertEquals(GpuVendor.MALI, GpuVendorClassifier.classify(vendorId = 0x13B5))
        assertEquals(GpuVendor.POWERVR, GpuVendorClassifier.classify(vendorId = 0x1010))
        assertEquals(GpuVendor.XCLIPSE, GpuVendorClassifier.classify(vendorId = 0x1002))
        assertEquals(GpuVendor.XCLIPSE, GpuVendorClassifier.classify(vendorId = 0x144D))

        assertEquals(GpuVendor.ADRENO, GpuVendorClassifier.classify(renderer = "Adreno (TM) 750"))
        assertEquals(GpuVendor.MALI, GpuVendorClassifier.classify(renderer = "Mali-G715-Immortalis MC11"))
        assertEquals(GpuVendor.MALI, GpuVendorClassifier.classify(eglVendor = "ARM"))
        assertEquals(GpuVendor.POWERVR, GpuVendorClassifier.classify(renderer = "PowerVR Rogue GE8320"))
        assertEquals(GpuVendor.XCLIPSE, GpuVendorClassifier.classify(renderer = "Samsung Xclipse 940"))
        assertEquals(GpuVendor.UNKNOWN, GpuVendorClassifier.classify(renderer = "llvmpipe (LLVM 19, 128 bits)"))
        assertEquals(GpuVendor.UNKNOWN, GpuVendorClassifier.classify(renderer = "WarmFrame Renderer"))

        assertEquals(0x5143, GpuVendorClassifier.parseVendorId("0x5143"))
        assertEquals(0x13B5, GpuVendorClassifier.parseVendorId("5045"))
    }

    @Test
    fun deviceProfileAndManifestRoundTripJson() {
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
        val profile = DeviceProfile(
            schemaVersion = 1,
            deviceModel = "Tablet Pro 12",
            androidRelease = "16",
            sdkInt = 36,
            detectedAtEpochMs = 1_766_000_000_000L,
            soc = SocInfo(
                model = "SM8650",
                hardware = "pineapple",
                manufacturer = "Qualcomm",
                architecture = "8",
                cpuCount = 8,
                clusters = listOf(
                    CpuCluster(listOf(0, 1), "LITTLE", 307, 2265),
                    CpuCluster(listOf(2, 3, 4, 5, 6), "BIG", 499, 3148),
                    CpuCluster(listOf(7), "PRIME", 672, 3302)
                ),
                supportedAbis = listOf("arm64-v8a")
            ),
            gpu = GpuInfo(
                vendor = GpuVendor.ADRENO,
                renderer = "Adreno (TM) 750",
                eglVendor = "Qualcomm",
                eglVersion = "1.5",
                vulkanApiVersion = "1.3.280",
                vulkanMajor = 1,
                vulkanMinor = 3,
                vulkanPatch = 280,
                vulkanExtensions = listOf("VK_KHR_swapchain", "VK_KHR_driver_properties")
            ),
            memory = MemoryInfo(
                totalRamBytes = 12L * 1024 * 1024 * 1024,
                availableRamBytes = 7L * 1024 * 1024 * 1024,
                recommendedVmRamMiB = 6144
            ),
            storage = StorageInfo(
                totalInternalBytes = 256L * 1024 * 1024 * 1024,
                availableInternalBytes = 180L * 1024 * 1024 * 1024
            ),
            display = DisplayInfo(
                widthPx = 2800,
                heightPx = 1752,
                densityDpi = 320,
                refreshRateHz = 144f,
                supportedRefreshRates = listOf(144f, 120f, 60f)
            ),
            avf = AvfInfo(
                apexPresent = true,
                frameworkClassPresent = true,
                pkvmEnabled = false,
                customVmSupported = false,
                blockedReason = "pKVM restricted by SELinux"
            ),
            cameras = listOf(
                CameraDeviceProfile(id = "0", facing = "BACK", maxWidth = 4096, maxHeight = 3072, maxFps = 60),
                CameraDeviceProfile(id = "1", facing = "FRONT", maxWidth = 1920, maxHeight = 1080, maxFps = 30)
            ),
            audio = AudioCapabilities(
                aaudioSupported = true,
                lowLatencySupported = true,
                proAudioSupported = true,
                nativeSampleRateHz = 48000,
                framesPerBuffer = 128
            )
        )

        val encodedProfile = json.encodeToString(profile)
        val decodedProfile = json.decodeFromString<DeviceProfile>(encodedProfile)
        assertEquals(profile, decodedProfile)

        val manifest = DriverProfileSelector.select(profile)
        val encodedManifest = json.encodeToString(manifest)
        val decodedManifest = json.decodeFromString<DriverManifest>(encodedManifest)
        assertEquals(manifest, decodedManifest)
    }
}
