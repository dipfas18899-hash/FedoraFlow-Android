package org.fedoraflow.core.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.fedoraflow.core.model.DesktopEnvironment
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.FedoraReleaseAsset
import org.fedoraflow.core.model.InstallStage
import org.fedoraflow.core.model.RuntimeMode

/**
 * High-level runtime coordinator orchestrating:
 * Profiling -> Download -> SHA-256 Verify -> Atomic OCI Extract -> Configure ->
 * Bootstrap Desktop -> Launch (Mode A AVF if supported & ready, else Mode B Universal PRoot).
 */
class FedoraRuntimeManager(
    private val context: Context,
    val paths: RuntimePaths = RuntimePaths.fromFilesDir(context.filesDir),
    val rootfsManager: FedoraRootfsManager = FedoraRootfsManager(paths),
    val phantomProcessMonitor: PhantomProcessMonitor = PhantomProcessMonitor(),
    val prootEngine: ProotEngine = ProotEngine(paths, rootfsManager, phantomProcessMonitor),
    val avfEngine: AvfVmEngine = AvfVmEngine(paths)
) {
    private val _stage = MutableStateFlow(InstallStage.IDLE)
    val stage: StateFlow<InstallStage> = _stage.asStateFlow()

    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress.asStateFlow()

    private val _statusMessage = MutableStateFlow("Tap Install & Launch Fedora to begin")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _activeRuntimeMode = MutableStateFlow(RuntimeMode.PROOT)
    val activeRuntimeMode: StateFlow<RuntimeMode> = _activeRuntimeMode.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _errorDetail = MutableStateFlow<String?>(null)
    val errorDetail: StateFlow<String?> = _errorDetail.asStateFlow()

    val lastPhantomAssessment: StateFlow<PhantomProcessMonitor.PhantomProcessAssessment?> =
        prootEngine.lastPhantomAssessment

    data class RuntimeLaunchOutcome(
        val runtimeMode: RuntimeMode,
        val fallbackReason: String? = null,
        val avfConfigFile: File? = null,
        val avfManualAdbCommand: String? = null
    )

    fun getInstallStatus(): FedoraRootfsManager.InstallStatus = rootfsManager.getInstallStatus()

    fun isRunning(): Boolean = prootEngine.isRunning() || avfEngine.isRunning()

    fun getPhantomProcessGuidance(): PhantomProcessMonitor.PhantomProcessGuidance =
        phantomProcessMonitor.getGuidance(
            sdkInt = Build.VERSION.SDK_INT,
            shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(context)
        )

    /**
     * Full end-to-end setup and launch flow.
     */
    suspend fun installAndLaunch(
        deviceProfile: DeviceProfile,
        manifest: DriverManifest,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE4,
        softwareFallback: Boolean = false,
        forceRebootstrap: Boolean = false,
        candidates: List<FedoraReleaseAsset> = FedoraRootfsManager.DEFAULT_ASSETS,
        onBeforeLaunchDisplay: (suspend () -> Unit)? = null
    ): RuntimeLaunchOutcome = withContext(Dispatchers.IO) {
        _errorDetail.value = null
        try {
            updateStage(InstallStage.PROFILING, "Preparing runtime directories and hardware manifest")
            paths.ensureDirectories()
            val dnsServers = queryHostDnsServers()
            val shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(context)

            if (!rootfsManager.isRootfsInstalled()) {
                val scripts = readBundledBootstrapScripts()
                updateStage(InstallStage.DOWNLOADING, "Downloading Fedora ARM64 container image")
                rootfsManager.downloadVerifyAndInstall(
                    candidates = candidates,
                    dnsServers = dnsServers,
                    bootstrapScripts = scripts,
                    onLog = ::appendLog,
                    onDownloadProgress = { dl ->
                        val stageBase = InstallStage.DOWNLOADING.fraction
                        val stageSpan = InstallStage.VERIFYING.fraction - stageBase
                        _progress.value = (stageBase + dl.fraction * stageSpan).coerceIn(0f, 1f)
                        _statusMessage.value =
                            "Downloading Fedora ${dl.asset.fedoraVersion} (${(dl.fraction * 100).toInt()}%)"
                    },
                    onVerifyProgress = { read, total ->
                        _stage.value = InstallStage.VERIFYING
                        val frac = if (total > 0L) read.toFloat() / total.toFloat() else 0f
                        val stageBase = InstallStage.VERIFYING.fraction
                        val stageSpan = InstallStage.EXTRACTING.fraction - stageBase
                        _progress.value = (stageBase + frac * stageSpan).coerceIn(0f, 1f)
                        _statusMessage.value = "Verifying SHA-256 (${(frac * 100).toInt()}%)"
                    },
                    onExtractProgress = { ex ->
                        _stage.value = InstallStage.EXTRACTING
                        val frac = if (ex.totalLayers > 0) ex.currentLayer.toFloat() / ex.totalLayers.toFloat() else 0.5f
                        val stageBase = InstallStage.EXTRACTING.fraction
                        val stageSpan = InstallStage.CONFIGURING_DRIVERS.fraction - stageBase
                        _progress.value = (stageBase + frac * stageSpan).coerceIn(0f, 1f)
                        _statusMessage.value = ex.phase
                    }
                )
            } else {
                appendLog("Existing Fedora rootfs detected; refreshing bootstrap scripts and network config")
                rootfsManager.syncNetworkConfig(paths.rootfsDir, dnsServers)
                rootfsManager.ensureMachineId(paths.rootfsDir)
                rootfsManager.copyBootstrapScriptsFromAssets(context, paths.rootfsDir)
            }

            updateStage(InstallStage.CONFIGURING_DRIVERS, "Preparing PRoot libraries and driver manifest")
            prootEngine.prepareEnvironment(getNativeLibraryDir(), dnsServers)
            avfEngine.writeConfig(manifest)

            if (forceRebootstrap || !rootfsManager.isBootstrapComplete()) {
                updateStage(InstallStage.BOOTSTRAPPING_DESKTOP, "Running Fedora base bootstrap")
                val bootstrapExit = runGuestScript(
                    scriptPath = "${RuntimePaths.GUEST_BOOTSTRAP_ABS_PATH}/fedora_bootstrap.sh",
                    manifest = manifest,
                    sdkInt = deviceProfile.sdkInt,
                    shizukuInstalled = shizukuInstalled,
                    dnsServers = dnsServers
                )
                if (bootstrapExit != 0) {
                    throw IOException("fedora_bootstrap.sh failed with exit code $bootstrapExit")
                }
            }

            if (forceRebootstrap || !rootfsManager.isDesktopInstalled(desktop)) {
                updateStage(
                    InstallStage.BOOTSTRAPPING_DESKTOP,
                    "Installing ${desktop.displayName} (~${desktop.approxSizeMb} MB)"
                )
                val installScript = when (desktop) {
                    DesktopEnvironment.XFCE4 -> "install_xfce4.sh"
                    DesktopEnvironment.LXQT -> "install_lxqt.sh"
                }
                val args = if (forceRebootstrap) listOf("--force") else emptyList()
                val desktopExit = runGuestScript(
                    scriptPath = "${RuntimePaths.GUEST_BOOTSTRAP_ABS_PATH}/$installScript",
                    args = args,
                    manifest = manifest,
                    sdkInt = deviceProfile.sdkInt,
                    shizukuInstalled = shizukuInstalled,
                    dnsServers = dnsServers
                )
                if (desktopExit != 0) {
                    throw IOException("$installScript failed with exit code $desktopExit")
                }
            }

            if (onBeforeLaunchDisplay != null) {
                updateStage(InstallStage.STARTING_BRIDGES, "Starting Audio, Camera & D-Bus bridges")
                onBeforeLaunchDisplay.invoke()
            }

            launchDesktop(
                deviceProfile = deviceProfile,
                manifest = manifest,
                desktop = desktop,
                softwareFallback = softwareFallback,
                dnsServers = dnsServers
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            appendLog("Setup cancelled by user")
            updateStage(InstallStage.IDLE, "Setup cancelled")
            throw ce
        } catch (t: Throwable) {
            val message = t.message ?: t::class.java.simpleName
            appendLog("ERROR: $message")
            _errorDetail.value = message
            _stage.value = InstallStage.FAILED
            _statusMessage.value = "Setup failed: $message"
            throw t
        }
    }

    /**
     * Launches the desktop environment using Mode A (AVF VM) if configured and ready, otherwise
     * falls back cleanly to Mode B (Universal PRoot).
     */
    suspend fun launchDesktop(
        deviceProfile: DeviceProfile,
        manifest: DriverManifest,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE4,
        softwareFallback: Boolean = false,
        dnsServers: List<String> = queryHostDnsServers()
    ): RuntimeLaunchOutcome = withContext(Dispatchers.IO) {
        updateStage(InstallStage.LAUNCHING_DISPLAY, "Launching ${desktop.displayName}")
        val shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(context)

        var fallbackReason: String? = null
        var avfConfigFile: File? = null
        var manualAdbCmd: String? = null

        if (manifest.runtimeMode == RuntimeMode.AVF_VM) {
            when (val avfResult = avfEngine.prepareOrLaunch(context, deviceProfile, manifest, onLog = ::appendLog)) {
                is AvfVmEngine.LaunchResult.Started -> {
                    _activeRuntimeMode.value = RuntimeMode.AVF_VM
                    updateStage(InstallStage.RUNNING, "FedoraFlow running in AVF Linux VM (Mode A)")
                    return@withContext RuntimeLaunchOutcome(
                        runtimeMode = RuntimeMode.AVF_VM,
                        avfConfigFile = avfResult.configFile
                    )
                }

                is AvfVmEngine.LaunchResult.FallbackRequired -> {
                    fallbackReason = avfResult.reason
                    avfConfigFile = avfResult.configFile
                    manualAdbCmd = avfResult.manualAdbCommand
                    appendLog("AVF unavailable (${avfResult.reason}); launching Mode B (Universal PRoot)")
                }
            }
        }

        // Mode B: Universal PRoot
        val guestCmd = mutableListOf(
            "/bin/bash",
            "${RuntimePaths.GUEST_BOOTSTRAP_ABS_PATH}/launch_desktop.sh",
            desktop.id
        )
        if (softwareFallback) {
            guestCmd += "--llvmpipe"
        }
        val extraEnv = if (softwareFallback) {
            mapOf(
                "FEDORAFLOW_SOFTWARE_FALLBACK" to "1",
                "LIBGL_ALWAYS_SOFTWARE" to "1",
                "GALLIUM_DRIVER" to "llvmpipe",
                "MESA_LOADER_DRIVER_OVERRIDE" to "llvmpipe",
                "LP_NUM_THREADS" to manifest.preferredThreads.coerceAtLeast(1).toString()
            )
        } else {
            emptyMap()
        }

        val spec = ProotCommandBuilder.ProotLaunchSpec(
            nativeLibraryDir = getNativeLibraryDir(),
            paths = paths,
            driverManifest = manifest,
            guestCommand = guestCmd,
            extraEnv = extraEnv
        )

        prootEngine.start(
            spec = spec,
            sdkInt = deviceProfile.sdkInt,
            shizukuInstalled = shizukuInstalled,
            dnsServers = dnsServers,
            onOutputLine = ::appendLog,
            onExit = { event ->
                appendLog("Desktop session exited with code ${event.exitCode} after ${event.durationMs}ms")
                if (event.phantomAssessment.detected) {
                    appendLog("PPK Warning: ${event.phantomAssessment.summary}")
                }
                if (_stage.value == InstallStage.RUNNING) {
                    _stage.value = if (event.exitCode == 0) InstallStage.IDLE else InstallStage.FAILED
                    _statusMessage.value = if (event.exitCode == 0) {
                        "Fedora session stopped"
                    } else {
                        event.phantomAssessment.summary
                    }
                    if (event.exitCode != 0) {
                        _errorDetail.value = event.phantomAssessment.summary
                    }
                }
            }
        )

        _activeRuntimeMode.value = RuntimeMode.PROOT
        updateStage(
            InstallStage.RUNNING,
            if (fallbackReason != null) {
                "FedoraFlow desktop active (Mode B PRoot fallback)"
            } else {
                "FedoraFlow desktop active (${desktop.displayName})"
            }
        )

        RuntimeLaunchOutcome(
            runtimeMode = RuntimeMode.PROOT,
            fallbackReason = fallbackReason,
            avfConfigFile = avfConfigFile,
            avfManualAdbCommand = manualAdbCmd
        )
    }

    suspend fun runGuestCommand(
        guestCommand: List<String>,
        manifest: DriverManifest,
        sdkInt: Int = Build.VERSION.SDK_INT,
        timeoutMs: Long? = null
    ): Int = prootEngine.runCommand(
        spec = ProotCommandBuilder.ProotLaunchSpec(
            nativeLibraryDir = getNativeLibraryDir(),
            paths = paths,
            driverManifest = manifest,
            guestCommand = guestCommand
        ),
        sdkInt = sdkInt,
        shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(context),
        dnsServers = queryHostDnsServers(),
        timeoutMs = timeoutMs,
        onOutputLine = ::appendLog
    )

    suspend fun stopSession() {
        appendLog("Stopping active FedoraFlow session")
        prootEngine.stop()
        avfEngine.stop()
        if (_stage.value == InstallStage.RUNNING) {
            updateStage(InstallStage.IDLE, "Fedora session stopped")
        }
    }

    private suspend fun runGuestScript(
        scriptPath: String,
        args: List<String> = emptyList(),
        manifest: DriverManifest,
        sdkInt: Int,
        shizukuInstalled: Boolean,
        dnsServers: List<String>
    ): Int {
        val cmd = listOf("/bin/bash", scriptPath) + args
        return prootEngine.runCommand(
            spec = ProotCommandBuilder.ProotLaunchSpec(
                nativeLibraryDir = getNativeLibraryDir(),
                paths = paths,
                driverManifest = manifest,
                guestCommand = cmd
            ),
            sdkInt = sdkInt,
            shizukuInstalled = shizukuInstalled,
            dnsServers = dnsServers,
            onOutputLine = ::appendLog
        )
    }

    private fun readBundledBootstrapScripts(): Map<String, ByteArray> {
        val names = runCatching { context.assets.list("bootstrap") }.getOrNull() ?: return emptyMap()
        val scripts = linkedMapOf<String, ByteArray>()
        for (name in names) {
            if (name.endsWith(".sh") || name.endsWith(".py")) {
                runCatching {
                    context.assets.open("bootstrap/$name").use { input ->
                        scripts[name] = input.readBytes()
                    }
                }
            }
        }
        return scripts
    }

    private fun getNativeLibraryDir(): File = File(context.applicationInfo.nativeLibraryDir)

    private fun queryHostDnsServers(): List<String> {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val linkProps = cm?.getLinkProperties(cm.activeNetwork)
            val dns = linkProps?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty()
            dns.ifEmpty { FedoraRootfsManager.DEFAULT_DNS_SERVERS }
        }.getOrDefault(FedoraRootfsManager.DEFAULT_DNS_SERVERS)
    }

    private fun updateStage(stage: InstallStage, message: String) {
        _stage.value = stage
        _progress.value = stage.fraction
        _statusMessage.value = message
        appendLog("[${stage.name}] $message")
    }

    private fun appendLog(line: String) {
        val current = _logs.value
        val updated = if (current.size >= MAX_LOG_LINES) {
            current.subList(current.size - MAX_LOG_LINES + 1, current.size) + line
        } else {
            current + line
        }
        _logs.value = updated
    }

    companion object {
        private const val MAX_LOG_LINES = 500
    }
}
