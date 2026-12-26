package org.fedoraflow.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fedoraflow.app.AppContainer
import org.fedoraflow.app.FedoraFlowApp
import org.fedoraflow.app.service.FedoraSessionService
import org.fedoraflow.core.bridges.SharedFolderInfo
import org.fedoraflow.core.display.DisplayBridgeState
import org.fedoraflow.core.display.DisplayResolutionMode
import org.fedoraflow.core.display.DisplayTouchMode
import org.fedoraflow.core.display.GpuAcceleratorConfig
import org.fedoraflow.core.display.RendererProbeResult
import org.fedoraflow.core.display.WatchdogState
import org.fedoraflow.core.display.X11DisplayBridge
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeTelemetry
import org.fedoraflow.core.model.CpuCluster
import org.fedoraflow.core.model.DesktopEnvironment
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.FedoraSessionState
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.InstallStage
import org.fedoraflow.core.model.RuntimeMode
import org.fedoraflow.core.profiler.DriverProfileSelector
import org.fedoraflow.core.runtime.PhantomProcessMonitor
import java.io.File
import java.util.Locale

enum class BridgeKind {
    GPU,
    AUDIO,
    CAMERA,
    NOTIFICATIONS,
    CLIPBOARD
}

data class PermissionRequestEvent(
    val permissions: List<String>,
    val sourceBridge: BridgeKind? = null
)

data class StageStepInfo(
    val stage: InstallStage,
    val label: String,
    val isCompleted: Boolean,
    val isCurrent: Boolean,
    val isFailed: Boolean
)

data class FedoraFlowUiState(
    val deviceProfile: DeviceProfile? = null,
    val driverManifest: DriverManifest? = null,
    val sessionState: FedoraSessionState = FedoraSessionState(),
    val bridgeTelemetry: BridgeTelemetry = BridgeTelemetry(),
    val watchdogState: WatchdogState = WatchdogState(),
    val displayState: DisplayBridgeState = DisplayBridgeState(),
    val selectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE4,
    val gpuOverride: GpuStack? = null,
    val phantomWarning: String? = null,
    val phantomGuidance: PhantomProcessMonitor.PhantomProcessGuidance? = null,
    val logs: List<String> = emptyList(),
    val shizukuInstalled: Boolean = false,
    val isBusy: Boolean = false,
    val cameraFrontFacing: Boolean = true,
    val sharedFolders: List<SharedFolderInfo> = emptyList(),
    val adbCopiedFeedback: Boolean = false,
    val avfFallbackNote: String? = null,
    val fedoraVersionLabel: String = "44",
    val isBatteryOptimizationExempt: Boolean = false
)

/**
 * Pure-JVM helpers for UI state mapping, permission resolution, and stepper progress.
 */
object FedoraUiLogic {
    val SETUP_STAGES: List<InstallStage> = listOf(
        InstallStage.PROFILING,
        InstallStage.DOWNLOADING,
        InstallStage.VERIFYING,
        InstallStage.EXTRACTING,
        InstallStage.CONFIGURING_DRIVERS,
        InstallStage.BOOTSTRAPPING_DESKTOP,
        InstallStage.STARTING_BRIDGES,
        InstallStage.LAUNCHING_DISPLAY,
        InstallStage.RUNNING
    )

    fun buildStageSteps(
        currentStage: InstallStage,
        errorDetail: String? = null
    ): List<StageStepInfo> {
        if (currentStage == InstallStage.IDLE) {
            return SETUP_STAGES.map { stage ->
                StageStepInfo(
                    stage = stage,
                    label = shortStageLabel(stage),
                    isCompleted = false,
                    isCurrent = false,
                    isFailed = false
                )
            }
        }
        if (currentStage == InstallStage.FAILED) {
            return SETUP_STAGES.mapIndexed { idx, stage ->
                StageStepInfo(
                    stage = stage,
                    label = shortStageLabel(stage),
                    isCompleted = false,
                    isCurrent = idx == 0 && !errorDetail.isNullOrBlank(),
                    isFailed = idx == 0
                )
            }
        }
        val activeIdx = SETUP_STAGES.indexOf(currentStage)
        return SETUP_STAGES.mapIndexed { idx, stage ->
            val completed = currentStage == InstallStage.RUNNING || (activeIdx >= 0 && idx < activeIdx)
            val current = currentStage != InstallStage.RUNNING && idx == activeIdx
            StageStepInfo(
                stage = stage,
                label = shortStageLabel(stage),
                isCompleted = completed,
                isCurrent = current,
                isFailed = false
            )
        }
    }

    fun shortStageLabel(stage: InstallStage): String = when (stage) {
        InstallStage.IDLE -> "Ready"
        InstallStage.PROFILING -> "Hardware scan"
        InstallStage.DOWNLOADING -> "Download rootfs"
        InstallStage.VERIFYING -> "Verify SHA-256"
        InstallStage.EXTRACTING -> "Extract OCI layers"
        InstallStage.CONFIGURING_DRIVERS -> "Apply drivers"
        InstallStage.BOOTSTRAPPING_DESKTOP -> "Bootstrap desktop"
        InstallStage.STARTING_BRIDGES -> "Start bridges"
        InstallStage.LAUNCHING_DISPLAY -> "Launch X11"
        InstallStage.RUNNING -> "Active"
        InstallStage.FAILED -> "Failed"
    }

    fun computeInstallButtonLabel(
        isInstalled: Boolean,
        isRunning: Boolean,
        stage: InstallStage
    ): String = when {
        isRunning || stage == InstallStage.RUNNING -> "Open Workspace"
        isBusyStage(stage) -> "Setting Up Fedora…"
        isInstalled -> "Launch Fedora Desktop"
        else -> "Install & Launch Fedora"
    }

    fun isBusyStage(stage: InstallStage): Boolean = stage != InstallStage.IDLE &&
        stage != InstallStage.RUNNING &&
        stage != InstallStage.FAILED

    fun permissionsForBridge(kind: BridgeKind, sdkInt: Int): List<String> = when (kind) {
        BridgeKind.CAMERA -> listOf(Manifest.permission.CAMERA)
        BridgeKind.AUDIO -> listOf(Manifest.permission.RECORD_AUDIO)
        BridgeKind.NOTIFICATIONS -> if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyList()
        }
        BridgeKind.GPU, BridgeKind.CLIPBOARD -> emptyList()
    }

    fun sanitizeScalingPercent(percent: Int): Int = percent.coerceIn(50, 200)

    fun formatBytesGiB(bytes: Long): String {
        if (bytes <= 0L) return "0.0 GiB"
        val gib = bytes / (1024.0 * 1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f GiB", gib)
    }

    fun computeClusterSummary(clusters: List<CpuCluster>, cpuCount: Int): String {
        if (clusters.isEmpty()) return "$cpuCount cores"
        val grouped = clusters.joinToString(" + ") { cluster ->
            val maxGhz = cluster.maxMhz / 1000.0
            if (cluster.maxMhz > 0) {
                "${cluster.coreIndices.size}× ${cluster.role} (${String.format(Locale.US, "%.2f", maxGhz)} GHz)"
            } else {
                "${cluster.coreIndices.size}× ${cluster.role}"
            }
        }
        return "$cpuCount cores · $grouped"
    }
}

class FedoraFlowViewModel(
    private val app: FedoraFlowApp
) : ViewModel() {

    private val container: AppContainer = app.container

    private data class LocalUiState(
        val deviceProfile: DeviceProfile? = null,
        val driverManifest: DriverManifest? = null,
        val selectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE4,
        val gpuOverride: GpuStack? = null,
        val isInstalled: Boolean = false,
        val fedoraVersionLabel: String = "44",
        val shizukuInstalled: Boolean = false,
        val phantomGuidance: PhantomProcessMonitor.PhantomProcessGuidance? = null,
        val isBusy: Boolean = false,
        val cameraFrontFacing: Boolean = true,
        val adbCopiedFeedback: Boolean = false,
        val avfFallbackNote: String? = null,
        val extraLogs: List<String> = emptyList(),
        val isBatteryOptimizationExempt: Boolean = false
    )

    private data class RuntimeSnapshot(
        val stage: InstallStage,
        val progress: Float,
        val statusMessage: String,
        val runtimeMode: RuntimeMode,
        val logs: List<String>,
        val errorDetail: String?
    )

    private val localState = MutableStateFlow(
        LocalUiState(
            deviceProfile = container.profiler.loadCachedProfile(),
            driverManifest = container.profiler.loadCachedManifest(),
            isInstalled = container.runtimeManager.getInstallStatus().let {
                it.rootfsInstalled && it.bootstrapComplete
            },
            fedoraVersionLabel = container.runtimeManager.getInstallStatus().fedoraVersion ?: "44",
            shizukuInstalled = PhantomProcessMonitor.isShizukuInstalled(app),
            phantomGuidance = container.runtimeManager.getPhantomProcessGuidance(),
            isBatteryOptimizationExempt = queryBatteryOptimizationExempt()
        )
    )

    val updateState = container.updateManager.state

    private val _permissionEvents = MutableSharedFlow<PermissionRequestEvent>(extraBufferCapacity = 8)
    val permissionEvents: SharedFlow<PermissionRequestEvent> = _permissionEvents.asSharedFlow()

    private val _openWorkspaceEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val openWorkspaceEvents: SharedFlow<Unit> = _openWorkspaceEvents.asSharedFlow()

    private var setupJob: Job? = null
    private var copiedFeedbackJob: Job? = null
    private var pendingEnableCamera = false

    val displayBridge: X11DisplayBridge
        get() = container.displayBridge

    private val runtimeSnapshotFlow = combine(
        container.runtimeManager.stage,
        container.runtimeManager.progress,
        container.runtimeManager.statusMessage,
        container.runtimeManager.activeRuntimeMode,
        container.runtimeManager.logs
    ) { stage, progress, statusMessage, runtimeMode, logs ->
        RuntimeSnapshot(
            stage = stage,
            progress = progress,
            statusMessage = statusMessage,
            runtimeMode = runtimeMode,
            logs = logs,
            errorDetail = container.runtimeManager.errorDetail.value
        )
    }.combine(container.runtimeManager.errorDetail) { snap, err ->
        snap.copy(errorDetail = err)
    }

    private val telemetryAndDisplayFlow = combine(
        container.bridgeManager.telemetry,
        container.watchdog.state,
        container.displayBridge.state,
        container.bridgeManager.clipboardStorageBridge.sharedFolders,
        container.runtimeManager.lastPhantomAssessment
    ) { telemetry, watchdog, display, folders, phantom ->
        TelemetryBundle(telemetry, watchdog, display, folders, phantom)
    }

    val uiState: StateFlow<FedoraFlowUiState> = combine(
        localState,
        runtimeSnapshotFlow,
        telemetryAndDisplayFlow
    ) { local, runtime, bundle ->
        val effectiveGpuStack = bundle.watchdog.activeStack.takeIf {
            bundle.watchdog.health != BridgeHealth.STOPPED || bundle.watchdog.fallbackActive
        } ?: local.driverManifest?.gpuStack ?: GpuStack.LLVMPIPE

        val phantomMsg = bundle.phantom?.takeIf { it.detected }?.summary
            ?: bundle.telemetry.phantomProcessWarning

        val sessionRunning = runtime.stage == InstallStage.RUNNING ||
            container.runtimeManager.isRunning()

        val mergedLogs = (runtime.logs + local.extraLogs).takeLast(MAX_UI_LOG_LINES)

        val sessionState = FedoraSessionState(
            stage = runtime.stage,
            progress = runtime.progress,
            statusMessage = runtime.statusMessage,
            isInstalled = local.isInstalled,
            isRunning = sessionRunning,
            selectedDesktop = local.selectedDesktop,
            activeRuntimeMode = runtime.runtimeMode,
            activeGpuStack = effectiveGpuStack,
            gpuOverride = local.gpuOverride,
            errorDetail = runtime.errorDetail,
            logs = mergedLogs
        )

        val effectiveTelemetry = bundle.telemetry.copy(
            gpu = if (bundle.watchdog.health != BridgeHealth.STOPPED || bundle.watchdog.fallbackActive) {
                bundle.watchdog.toBridgeItemStatus().copy(enabled = bundle.telemetry.gpu.enabled)
            } else {
                bundle.telemetry.gpu
            },
            phantomProcessWarning = phantomMsg
        )

        FedoraFlowUiState(
            deviceProfile = local.deviceProfile,
            driverManifest = local.driverManifest,
            sessionState = sessionState,
            bridgeTelemetry = effectiveTelemetry,
            watchdogState = bundle.watchdog,
            displayState = bundle.display,
            selectedDesktop = local.selectedDesktop,
            gpuOverride = local.gpuOverride,
            phantomWarning = phantomMsg,
            phantomGuidance = local.phantomGuidance,
            logs = mergedLogs,
            shizukuInstalled = local.shizukuInstalled,
            isBusy = local.isBusy || FedoraUiLogic.isBusyStage(runtime.stage),
            cameraFrontFacing = local.cameraFrontFacing,
            sharedFolders = bundle.sharedFolders,
            adbCopiedFeedback = local.adbCopiedFeedback,
            avfFallbackNote = local.avfFallbackNote,
            fedoraVersionLabel = local.fedoraVersionLabel,
            isBatteryOptimizationExempt = local.isBatteryOptimizationExempt
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = FedoraFlowUiState(
            deviceProfile = localState.value.deviceProfile,
            driverManifest = localState.value.driverManifest,
            selectedDesktop = localState.value.selectedDesktop,
            shizukuInstalled = localState.value.shizukuInstalled,
            phantomGuidance = localState.value.phantomGuidance
        )
    )

    init {
        viewModelScope.launch {
            container.runtimeManager.lastPhantomAssessment.collect { assessment ->
                if (assessment != null && assessment.detected) {
                    container.bridgeManager.setPhantomProcessWarning(assessment.summary)
                }
            }
        }
        refreshHardwareProfile()
    }

    fun refreshHardwareProfile() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    container.profiler.profileAndPersist(gpuOverride = localState.value.gpuOverride)
                }.getOrNull()
            }
            val status = withContext(Dispatchers.IO) {
                container.runtimeManager.getInstallStatus()
            }
            val shizuku = PhantomProcessMonitor.isShizukuInstalled(app)
            val guidance = container.runtimeManager.getPhantomProcessGuidance()

            if (result != null) {
                val (profile, manifest) = result
                container.displayBridge.updateSupportedRefreshRates(profile.display.supportedRefreshRates)
                container.bridgeManager.updateAudioConfig(manifest.audioConfig, profile.audio)
                localState.update {
                    it.copy(
                        deviceProfile = profile,
                        driverManifest = manifest,
                        isInstalled = status.rootfsInstalled && status.bootstrapComplete,
                        fedoraVersionLabel = status.fedoraVersion ?: it.fedoraVersionLabel,
                        shizukuInstalled = shizuku,
                        phantomGuidance = guidance
                    )
                }
                appendUiLog("Profiled ${profile.soc.model} · ${profile.gpu.vendor} → ${manifest.gpuStack.displayName}")
            } else {
                localState.update {
                    it.copy(
                        isInstalled = status.rootfsInstalled && status.bootstrapComplete,
                        fedoraVersionLabel = status.fedoraVersion ?: it.fedoraVersionLabel,
                        shizukuInstalled = shizuku,
                        phantomGuidance = guidance
                    )
                }
            }
        }
    }

    fun selectDesktop(desktop: DesktopEnvironment) {
        localState.update { it.copy(selectedDesktop = desktop) }
        appendUiLog("Selected desktop preset: ${desktop.displayName}")
    }

    fun selectGpuOverride(override: GpuStack?) {
        val profile = localState.value.deviceProfile
        localState.update { it.copy(gpuOverride = override) }
        if (profile != null) {
            viewModelScope.launch(Dispatchers.IO) {
                val manifest = DriverProfileSelector.select(profile, gpuOverride = override)
                container.profiler.persistManifest(manifest)
                container.watchdog.resetForManualRetry(manifest.gpuStack)
                container.bridgeManager.updateAudioConfig(manifest.audioConfig, profile.audio)
                container.bridgeManager.setGpuEnabled(manifest.gpuStack != GpuStack.LLVMPIPE || override == GpuStack.LLVMPIPE)
                localState.update { it.copy(driverManifest = manifest) }
                appendUiLog(
                    if (override == null) {
                        "GPU override cleared (Auto → ${manifest.gpuStack.displayName})"
                    } else {
                        "GPU override set to ${override.displayName}"
                    }
                )
            }
        }
    }

    fun installAndLaunch() {
        if (setupJob?.isActive == true) return
        setupJob = viewModelScope.launch {
            localState.update { it.copy(isBusy = true, avfFallbackNote = null) }
            try {
                requestNotificationPermissionIfMissing()

                val profilePair = withContext(Dispatchers.IO) {
                    container.profiler.profileAndPersist(gpuOverride = localState.value.gpuOverride)
                }
                val (profile, manifest) = profilePair
                container.displayBridge.updateSupportedRefreshRates(profile.display.supportedRefreshRates)
                container.bridgeManager.updateAudioConfig(manifest.audioConfig, profile.audio)
                localState.update {
                    it.copy(deviceProfile = profile, driverManifest = manifest)
                }

                // Start foreground service so CameraX has a LifecycleOwner and bridges stay active.
                FedoraSessionService.start(app)

                val watchdogDecision = container.watchdog.runProbe(manifest.gpuStack)
                val softwareFallback = watchdogDecision.shouldFallback ||
                    watchdogDecision.recommendedStack == GpuStack.LLVMPIPE
                container.bridgeManager.updateGpuStatus(
                    enabled = true,
                    health = watchdogDecision.health,
                    detail = watchdogDecision.diagnosticMessage
                )

                val outcome = container.runtimeManager.installAndLaunch(
                    deviceProfile = profile,
                    manifest = manifest,
                    desktop = localState.value.selectedDesktop,
                    softwareFallback = softwareFallback,
                    onBeforeLaunchDisplay = {
                        container.bridgeManager.startEnabledBridges()
                        startEmbeddedX11IfReady(manifest, watchdogDecision.recommendedStack)
                    }
                )

                val status = withContext(Dispatchers.IO) {
                    container.runtimeManager.getInstallStatus()
                }
                localState.update {
                    it.copy(
                        isInstalled = status.rootfsInstalled && status.bootstrapComplete,
                        fedoraVersionLabel = status.fedoraVersion ?: it.fedoraVersionLabel,
                        avfFallbackNote = outcome.fallbackReason
                    )
                }
                _openWorkspaceEvents.tryEmit(Unit)
            } catch (_: CancellationException) {
                appendUiLog("Launch cancelled.")
            } catch (t: Throwable) {
                Log.w(TAG, "installAndLaunch failed safely", t)
                appendUiLog("Launch error: ${t.message ?: t::class.java.simpleName}")
            } finally {
                localState.update { it.copy(isBusy = false) }
            }
        }
    }

    fun launchExisting() {
        installAndLaunch()
    }

    fun shutdownSession() {
        setupJob?.cancel()
        setupJob = null
        viewModelScope.launch {
            localState.update { it.copy(isBusy = true) }
            try {
                FedoraSessionService.stop(app)
                withContext(Dispatchers.IO) {
                    container.runtimeManager.stopSession()
                    container.bridgeManager.stopAll()
                    container.displayBridge.stopEmbeddedServer()
                }
                appendUiLog("FedoraFlow session stopped cleanly.")
            } finally {
                localState.update { it.copy(isBusy = false) }
            }
        }
    }

    fun toggleBridge(kind: BridgeKind, enabled: Boolean) {
        when (kind) {
            BridgeKind.GPU -> {
                container.bridgeManager.setGpuEnabled(enabled)
                if (!enabled) {
                    selectGpuOverride(GpuStack.LLVMPIPE)
                } else if (localState.value.gpuOverride == GpuStack.LLVMPIPE) {
                    selectGpuOverride(null)
                }
            }

            BridgeKind.AUDIO -> {
                if (enabled && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    _permissionEvents.tryEmit(
                        PermissionRequestEvent(
                            permissions = FedoraUiLogic.permissionsForBridge(BridgeKind.AUDIO, Build.VERSION.SDK_INT),
                            sourceBridge = BridgeKind.AUDIO
                        )
                    )
                }
                container.bridgeManager.setAudioEnabled(enabled)
            }

            BridgeKind.CAMERA -> {
                if (enabled && !hasPermission(Manifest.permission.CAMERA)) {
                    pendingEnableCamera = true
                    _permissionEvents.tryEmit(
                        PermissionRequestEvent(
                            permissions = FedoraUiLogic.permissionsForBridge(BridgeKind.CAMERA, Build.VERSION.SDK_INT),
                            sourceBridge = BridgeKind.CAMERA
                        )
                    )
                    return
                }
                pendingEnableCamera = false
                container.bridgeManager.setCameraEnabled(enabled)
            }

            BridgeKind.NOTIFICATIONS -> {
                if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    _permissionEvents.tryEmit(
                        PermissionRequestEvent(
                            permissions = FedoraUiLogic.permissionsForBridge(BridgeKind.NOTIFICATIONS, Build.VERSION.SDK_INT),
                            sourceBridge = BridgeKind.NOTIFICATIONS
                        )
                    )
                }
                container.bridgeManager.setNotificationsEnabled(enabled)
            }

            BridgeKind.CLIPBOARD -> {
                container.bridgeManager.setClipboardStorageEnabled(enabled)
                container.displayBridge.setClipboardSyncEnabled(enabled)
            }
        }
    }

    fun toggleCameraLens() {
        val front = container.bridgeManager.toggleCameraLens()
        localState.update { it.copy(cameraFrontFacing = front) }
    }

    fun retryGpuAcceleration() {
        val manifest = localState.value.driverManifest ?: return
        val targetStack = localState.value.gpuOverride
            ?: localState.value.deviceProfile?.let { DriverProfileSelector.select(it).gpuStack }
            ?: manifest.gpuStack

        viewModelScope.launch {
            val resetState = container.watchdog.resetForManualRetry(targetStack)
            container.bridgeManager.updateGpuStatus(
                enabled = true,
                health = BridgeHealth.STARTING,
                detail = resetState.diagnosticMessage
            )
            appendUiLog("Retrying GPU stack: ${targetStack.displayName}")

            val decision = withContext(Dispatchers.IO) {
                container.watchdog.runProbe(targetStack)
            }
            container.bridgeManager.updateGpuStatus(
                enabled = true,
                health = decision.health,
                detail = decision.diagnosticMessage
            )
            if (container.runtimeManager.isRunning()) {
                withContext(Dispatchers.IO) {
                    startEmbeddedX11IfReady(manifest, decision.recommendedStack)
                }
            }
        }
    }

    fun reconnectMediaBridges() {
        viewModelScope.launch(Dispatchers.IO) {
            container.bridgeManager.restartAudio()
            if (container.bridgeManager.cameraBridge.status.value.enabled) {
                container.bridgeManager.startCamera()
            }
            container.bridgeManager.startClipboardStorage()
            appendUiLog("Reconnected Audio, Camera, and Clipboard bridges.")
        }
    }

    fun copyAdbCommand(context: Context) {
        val guidance = localState.value.phantomGuidance ?: return
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("FedoraFlow PPK Mitigation", guidance.combinedAdbHint))
        }
        copiedFeedbackJob?.cancel()
        copiedFeedbackJob = viewModelScope.launch {
            localState.update { it.copy(adbCopiedFeedback = true) }
            delay(2_500L)
            localState.update { it.copy(adbCopiedFeedback = false) }
        }
    }

    fun updateScaling(scalePercent: Int) {
        val sanitized = FedoraUiLogic.sanitizeScalingPercent(scalePercent)
        container.displayBridge.setResolutionScaling(
            mode = DisplayResolutionMode.SCALED,
            scalePercent = sanitized
        )
    }

    fun setTouchMode(mode: DisplayTouchMode) {
        container.displayBridge.setTouchMode(mode)
    }

    fun openNativeX11Host(context: Context) {
        runCatching {
            val intent = X11DisplayBridge.createLorieActivityIntent(context, AppContainer.LORIE_DOCUMENT_TAG)
            context.startActivity(intent)
        }.onFailure { err ->
            appendUiLog("Failed to open embedded X11 host: ${err.message}")
        }
    }

    fun onPermissionsResult(results: Map<String, Boolean>) {
        val cameraGranted = results[Manifest.permission.CAMERA] == true
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true

        if (pendingEnableCamera) {
            pendingEnableCamera = false
            if (cameraGranted) {
                container.bridgeManager.setCameraEnabled(true)
                appendUiLog("Camera permission granted; MJPEG bridge started.")
            } else {
                appendUiLog("Camera permission denied; bridge remains stopped.")
            }
        }
        if ((cameraGranted || micGranted) && container.runtimeManager.isRunning()) {
            FedoraSessionService.refreshForegroundType(app)
        }
    }

    private fun startEmbeddedX11IfReady(manifest: DriverManifest, effectiveStack: GpuStack) {
        val launchConfig = GpuAcceleratorConfig.resolve(
            manifest = manifest,
            gpuOverride = effectiveStack,
            sharedTmpDir = container.paths.tmpDir.absolutePath
        )
        val xkbCandidates = listOf(
            File(container.paths.rootfsDir, "usr/share/X11/xkb"),
            File("/usr/share/X11/xkb")
        )
        val xkbRoot = xkbCandidates.firstOrNull { it.isDirectory && it.canRead() }
        if (xkbRoot == null) {
            appendUiLog("Embedded X11 server deferred until guest XKB keymaps are present.")
            return
        }
        container.displayBridge.startEmbeddedServerSubprocess(
            context = app,
            launchConfig = launchConfig,
            sharedTmpDir = container.paths.tmpDir,
            xkbConfigRoot = xkbRoot,
            onOutputLine = ::appendUiLog,
            onExit = { code ->
                if (code != 0) {
                    container.watchdog.reportCrash("X11 server exited abnormally", code)
                }
            }
        )
        // Confirm renderer startup when subprocess launches cleanly.
        if (container.displayBridge.state.value.serverRunning) {
            container.watchdog.reportSuccess(effectiveStack.displayName)
        } else {
            container.watchdog.reportInitFailure("X11 server failed to start")
        }
    }

    private fun requestNotificationPermissionIfMissing() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            _permissionEvents.tryEmit(
                PermissionRequestEvent(
                    permissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
                    sourceBridge = BridgeKind.NOTIFICATIONS
                )
            )
        }
    }

    fun refreshBatteryOptimizationState() {
        localState.update { it.copy(isBatteryOptimizationExempt = queryBatteryOptimizationExempt()) }
    }

    fun requestBatteryOptimizationExemption(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pkg = context.packageName
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            context.startActivity(directIntent)
            true
        }.getOrDefault(false)
        if (!launched) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
    }

    fun checkForUpdates() = container.updateManager.checkForUpdates(manual = true)

    fun downloadAndInstallUpdate() = container.updateManager.downloadAndInstall()

    fun dismissUpdateDialog() = container.updateManager.dismissDialog()

    fun openUnknownAppsSettings() = container.updateManager.openUnknownAppsSettings()

    private fun queryBatteryOptimizationExempt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = app.getSystemService(PowerManager::class.java) ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(app.packageName) }.getOrDefault(false)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    private fun appendUiLog(line: String) {
        localState.update { current ->
            val next = (current.extraLogs + line).takeLast(MAX_UI_LOG_LINES)
            current.copy(extraLogs = next)
        }
    }

    private data class TelemetryBundle(
        val telemetry: BridgeTelemetry,
        val watchdog: WatchdogState,
        val display: DisplayBridgeState,
        val sharedFolders: List<SharedFolderInfo>,
        val phantom: PhantomProcessMonitor.PhantomProcessAssessment?
    )

    companion object {
        private const val TAG = "FedoraFlowViewModel"
        private const val MAX_UI_LOG_LINES = 500

        fun factory(app: FedoraFlowApp): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(FedoraFlowViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return FedoraFlowViewModel(app) as T
                }
            }
    }
}
