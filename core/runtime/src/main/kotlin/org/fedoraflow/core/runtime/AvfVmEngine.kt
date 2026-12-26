package org.fedoraflow.core.runtime

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.RuntimeMode

/**
 * Mode A (AVF / pKVM Linux VM) configuration writer and runner.
 *
 * Non-root Android apps without privileged `USE_CUSTOM_VIRTUAL_MACHINE` cannot directly invoke
 * custom unsigned VMs via `VirtualMachineManager`. This engine always writes the complete
 * `u_boot_vm_config.json` config so it is ready for Shizuku/ADB execution, probes sanctioned
 * `/apex/com.android.virt/bin/vm` availability, and returns a structured fallback explanation
 * guiding switch to Mode B ([RuntimeMode.PROOT]) whenever privileged VM execution is unavailable.
 */
class AvfVmEngine(
    private val paths: RuntimePaths
) {
    private val activeProcess = AtomicReference<Process?>(null)

    data class AvfAvailability(
        val apexVmBinaryPath: String?,
        val vmBinaryOnPath: String?,
        val shizukuInstalled: Boolean,
        val bootloaderPresent: Boolean,
        val diskImagePresent: Boolean,
        val pkvmEnabled: Boolean,
        val customVmSupported: Boolean,
        val blockedReason: String?
    ) {
        val hasVmBinary: Boolean get() = apexVmBinaryPath != null || vmBinaryOnPath != null
        val readyToLaunchDirect: Boolean
            get() = customVmSupported && hasVmBinary && bootloaderPresent && diskImagePresent
    }

    sealed class LaunchResult {
        data class Started(
            val configFile: File,
            val command: List<String>,
            val via: String
        ) : LaunchResult()

        data class FallbackRequired(
            val reason: String,
            val recommendedMode: RuntimeMode = RuntimeMode.PROOT,
            val configFile: File,
            val manualAdbCommand: String,
            val diagnostics: AvfAvailability
        ) : LaunchResult()
    }

    fun writeConfig(
        manifest: DriverManifest,
        bootloaderFile: File = paths.avfBootloaderFile,
        diskImageFile: File = paths.avfDiskImageFile,
        sharedPath: String = AvfVmConfigGenerator.DEFAULT_SHARED_PATH,
        sharedTag: String = AvfVmConfigGenerator.DEFAULT_SHARED_TAG
    ): File {
        paths.ensureDirectories()
        val spec = AvfVmConfigGenerator.fromDriverManifest(
            manifest = manifest,
            bootloaderPath = bootloaderFile.absolutePath,
            diskImagePath = diskImageFile.absolutePath,
            sharedPath = sharedPath,
            sharedTag = sharedTag
        )
        val json = AvfVmConfigGenerator.generateJsonString(spec)
        val target = paths.avfConfigFile
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Failed to persist AVF config: ${target.absolutePath}")
            }
        }
        return target
    }

    fun checkAvailability(
        context: Context,
        deviceProfile: DeviceProfile,
        bootloaderFile: File = paths.avfBootloaderFile,
        diskImageFile: File = paths.avfDiskImageFile
    ): AvfAvailability {
        val apexVm = File(APEX_VM_BINARY_PATH)
        val apexVmPath = if (apexVm.exists()) apexVm.absolutePath else null
        val pathVm = findExecutableOnPath("vm")
        val shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(context)

        return AvfAvailability(
            apexVmBinaryPath = apexVmPath,
            vmBinaryOnPath = pathVm,
            shizukuInstalled = shizukuInstalled,
            bootloaderPresent = bootloaderFile.isFile,
            diskImagePresent = diskImageFile.isFile,
            pkvmEnabled = deviceProfile.avf.pkvmEnabled,
            customVmSupported = deviceProfile.avf.customVmSupported,
            blockedReason = deviceProfile.avf.blockedReason
        )
    }

    fun isRunning(): Boolean = activeProcess.get()?.isAlive == true

    suspend fun prepareOrLaunch(
        context: Context,
        deviceProfile: DeviceProfile,
        manifest: DriverManifest,
        bootloaderFile: File = paths.avfBootloaderFile,
        diskImageFile: File = paths.avfDiskImageFile,
        onLog: (String) -> Unit = {}
    ): LaunchResult = withContext(Dispatchers.IO) {
        val configFile = writeConfig(manifest, bootloaderFile, diskImageFile)
        val availability = checkAvailability(context, deviceProfile, bootloaderFile, diskImageFile)
        val vmBin = availability.apexVmBinaryPath ?: availability.vmBinaryOnPath ?: APEX_VM_BINARY_PATH
        val manualAdbCmd = "adb shell \"$vmBin run --cpu-topology ${manifest.vmCpuTopology} ${configFile.absolutePath}\""

        onLog("Wrote AVF configuration to ${configFile.absolutePath}")

        val blockReason = when {
            !availability.customVmSupported ->
                availability.blockedReason
                    ?: "Custom unsigned AVF VMs are not supported on ${deviceProfile.deviceModel}. Switching to Mode B (Universal PRoot)."
            !availability.hasVmBinary ->
                "AVF `vm` runner was not found at $APEX_VM_BINARY_PATH or on PATH. Switching to Mode B (Universal PRoot)."
            !availability.bootloaderPresent || !availability.diskImagePresent ->
                "AVF config generated, but U-Boot (${bootloaderFile.name}) or disk image (${diskImageFile.name}) is not provisioned yet. Switching to Mode B (Universal PRoot)."
            else -> null
        }

        if (blockReason != null) {
            onLog(blockReason)
            return@withContext LaunchResult.FallbackRequired(
                reason = blockReason,
                recommendedMode = RuntimeMode.PROOT,
                configFile = configFile,
                manualAdbCommand = manualAdbCmd,
                diagnostics = availability
            )
        }

        // Attempt direct invocation only if current host context is permitted to execute `vm`.
        val command = listOf(vmBin, "run", "--cpu-topology", manifest.vmCpuTopology, configFile.absolutePath)
        return@withContext try {
            val process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .directory(paths.avfDir)
                .start()
            activeProcess.set(process)
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                        lines.forEach { onLog("[AVF] $it") }
                    }
                }
                activeProcess.compareAndSet(process, null)
            }, "fedoraflow-avf-io").apply { isDaemon = true }.start()

            // Brief wait to detect immediate permission-denied failure from unprivileged app context.
            if (process.waitFor(INITIAL_PROBE_MS, TimeUnit.MILLISECONDS)) {
                val exit = process.exitValue()
                activeProcess.compareAndSet(process, null)
                val reason = if (availability.shizukuInstalled) {
                    "Direct AVF launch exited ($exit) due to app sandbox permissions. Grant Shizuku or run via ADB, or switch to Mode B (Universal PRoot)."
                } else {
                    "Direct AVF launch exited ($exit) due to missing privileged USE_CUSTOM_VIRTUAL_MACHINE access. Install Shizuku/run via ADB, or switch to Mode B (Universal PRoot)."
                }
                LaunchResult.FallbackRequired(
                    reason = reason,
                    recommendedMode = RuntimeMode.PROOT,
                    configFile = configFile,
                    manualAdbCommand = manualAdbCmd,
                    diagnostics = availability
                )
            } else {
                LaunchResult.Started(
                    configFile = configFile,
                    command = command,
                    via = "direct-vm-runner"
                )
            }
        } catch (t: Throwable) {
            val shizukuNote = if (availability.shizukuInstalled) {
                "Shizuku detected; run via privileged shell or switch to Mode B (Universal PRoot)."
            } else {
                "Switch to Mode B (Universal PRoot) or invoke manually via ADB."
            }
            val reason = "Unable to launch AVF `vm` directly (${t.message ?: t::class.java.simpleName}). $shizukuNote"
            onLog(reason)
            LaunchResult.FallbackRequired(
                reason = reason,
                recommendedMode = RuntimeMode.PROOT,
                configFile = configFile,
                manualAdbCommand = manualAdbCmd,
                diagnostics = availability
            )
        }
    }

    suspend fun stop(gracefulTimeoutMs: Long = 3_000L) = withContext(Dispatchers.IO) {
        val process = activeProcess.getAndSet(null) ?: return@withContext
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(gracefulTimeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(1_000L, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun findExecutableOnPath(binaryName: String): String? {
        val pathEnv = System.getenv("PATH") ?: return null
        for (dir in pathEnv.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            val candidate = File(dir, binaryName)
            if (candidate.isFile && candidate.canExecute()) {
                return candidate.absolutePath
            }
        }
        // Fallback check using `which` on environments where PATH scanning misses wrappers.
        return runCatching {
            val proc = ProcessBuilder("which", binaryName).redirectErrorStream(true).start()
            val output = BufferedReader(InputStreamReader(proc.inputStream)).readLine()?.trim()
            if (proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0 && !output.isNullOrBlank()) {
                output
            } else {
                null
            }
        }.getOrNull()
    }

    companion object {
        const val APEX_VM_BINARY_PATH = "/apex/com.android.virt/bin/vm"
        private const val INITIAL_PROBE_MS = 400L
    }
}
