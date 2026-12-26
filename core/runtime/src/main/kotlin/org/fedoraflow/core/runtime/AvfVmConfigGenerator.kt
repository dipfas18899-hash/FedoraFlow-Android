package org.fedoraflow.core.runtime

import org.fedoraflow.core.model.DriverManifest
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates AVF `u_boot_vm_config.json` following the AOSP/AVF custom VM configuration schema
 * documented by `lfdevs/run-linux-on-android-guide/configurations/avf/u-boot/u_boot_vm_config.json`.
 */
object AvfVmConfigGenerator {
    const val DEFAULT_VM_NAME = "fedoraflow"
    const val DEFAULT_CPU_TOPOLOGY = "match_host"
    const val DEFAULT_PLATFORM_VERSION = "~1.0"
    const val DEFAULT_CONSOLE_INPUT_DEVICE = "hvc0"
    const val DEFAULT_NETWORK_BACKEND = "user"
    const val DEFAULT_GPU_BACKEND = "virglrenderer"
    const val DEFAULT_SHARED_PATH = "/sdcard"
    const val DEFAULT_SHARED_TAG = "sdcard"
    const val MIN_VM_MEMORY_MIB = 512

    data class AvfPartitionSpec(
        val label: String,
        val image: String,
        val writable: Boolean = true
    )

    data class AvfDiskSpec(
        val image: String,
        val writable: Boolean = true,
        val partitions: List<AvfPartitionSpec> = emptyList()
    )

    data class AvfSharedPathSpec(
        val sharedPath: String = DEFAULT_SHARED_PATH,
        val tag: String = DEFAULT_SHARED_TAG
    )

    data class AvfVmConfigSpec(
        val name: String = DEFAULT_VM_NAME,
        val bootloader: String,
        val disks: List<AvfDiskSpec>,
        val sharedPaths: List<AvfSharedPathSpec> = listOf(AvfSharedPathSpec()),
        val isProtected: Boolean = false,
        val cpuTopology: String = DEFAULT_CPU_TOPOLOGY,
        val platformVersion: String = DEFAULT_PLATFORM_VERSION,
        val memoryMiB: Int,
        val connectConsole: Boolean = true,
        val consoleOut: Boolean = true,
        val consoleInputDevice: String = DEFAULT_CONSOLE_INPUT_DEVICE,
        val networkBackend: String = DEFAULT_NETWORK_BACKEND,
        val autoMemoryBalloon: Boolean = true,
        val gpuBackend: String = DEFAULT_GPU_BACKEND,
        val gpuContextTypes: List<String> = listOf("virgl2")
    )

    fun fromDriverManifest(
        manifest: DriverManifest,
        bootloaderPath: String,
        diskImagePath: String,
        sharedPath: String = DEFAULT_SHARED_PATH,
        sharedTag: String = DEFAULT_SHARED_TAG
    ): AvfVmConfigSpec = AvfVmConfigSpec(
        name = DEFAULT_VM_NAME,
        bootloader = bootloaderPath,
        disks = listOf(AvfDiskSpec(image = diskImagePath, writable = true)),
        sharedPaths = listOf(AvfSharedPathSpec(sharedPath = sharedPath, tag = sharedTag)),
        isProtected = false,
        cpuTopology = manifest.vmCpuTopology.ifBlank { DEFAULT_CPU_TOPOLOGY },
        platformVersion = DEFAULT_PLATFORM_VERSION,
        memoryMiB = manifest.vmMemoryMiB.coerceAtLeast(MIN_VM_MEMORY_MIB),
        connectConsole = true,
        consoleOut = true,
        consoleInputDevice = DEFAULT_CONSOLE_INPUT_DEVICE,
        networkBackend = DEFAULT_NETWORK_BACKEND,
        autoMemoryBalloon = true,
        gpuBackend = DEFAULT_GPU_BACKEND,
        gpuContextTypes = listOf("virgl2")
    )

    fun generateJson(spec: AvfVmConfigSpec): JSONObject {
        require(spec.name.isNotBlank()) { "VM name must not be blank" }
        require(spec.bootloader.isNotBlank()) { "bootloader path must not be blank" }
        require(spec.disks.isNotEmpty()) { "At least one disk entry is required" }

        val disksArray = JSONArray()
        for (disk in spec.disks) {
            val diskObj = JSONObject()
            diskObj.put("image", disk.image)
            diskObj.put("writable", disk.writable)
            if (disk.partitions.isNotEmpty()) {
                val partitionsArray = JSONArray()
                for (partition in disk.partitions) {
                    val partObj = JSONObject()
                    partObj.put("label", partition.label)
                    partObj.put("image", partition.image)
                    partObj.put("writable", partition.writable)
                    partitionsArray.put(partObj)
                }
                diskObj.put("partitions", partitionsArray)
            }
            disksArray.put(diskObj)
        }

        val sharedPathArray = JSONArray()
        for (shared in spec.sharedPaths) {
            val sharedObj = JSONObject()
            sharedObj.put("sharedPath", shared.sharedPath)
            sharedObj.put("tag", shared.tag)
            sharedPathArray.put(sharedObj)
        }

        val networkObj = JSONObject().put("backend", spec.networkBackend)

        val contextTypesArray = JSONArray()
        for (contextType in spec.gpuContextTypes) {
            contextTypesArray.put(contextType)
        }
        val gpuObj = JSONObject()
            .put("backend", spec.gpuBackend)
            .put("context_types", contextTypesArray)

        return JSONObject()
            .put("name", spec.name)
            .put("bootloader", spec.bootloader)
            .put("disks", disksArray)
            .put("sharedPath", sharedPathArray)
            .put("protected", spec.isProtected)
            .put("cpu_topology", spec.cpuTopology)
            .put("platform_version", spec.platformVersion)
            .put("memory_mib", spec.memoryMiB.coerceAtLeast(MIN_VM_MEMORY_MIB))
            .put("connect_console", spec.connectConsole)
            .put("console_out", spec.consoleOut)
            .put("console_input_device", spec.consoleInputDevice)
            .put("network", networkObj)
            .put("auto_memory_balloon", spec.autoMemoryBalloon)
            .put("gpu", gpuObj)
    }

    fun generateJsonString(spec: AvfVmConfigSpec, indentSpaces: Int = 2): String =
        generateJson(spec).toString(indentSpaces)
}
