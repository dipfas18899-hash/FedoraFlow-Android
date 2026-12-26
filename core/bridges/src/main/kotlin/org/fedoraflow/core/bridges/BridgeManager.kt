package org.fedoraflow.core.bridges

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import org.fedoraflow.core.model.AudioBridgeConfig
import org.fedoraflow.core.model.AudioCapabilities
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import org.fedoraflow.core.model.BridgeTelemetry
import java.io.File

/**
 * Coordinates all FedoraFlow hardware bridges and exposes a unified [StateFlow] of [BridgeTelemetry]
 * with independent start/stop/toggle controls for GPU, Audio, Camera, Notifications, and Clipboard/Storage.
 */
class BridgeManager(
    context: Context,
    val sharedTmpDir: File,
    private var audioConfig: AudioBridgeConfig = AudioBridgeConfig(),
    private var audioCapabilities: AudioCapabilities? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val appContext = context.applicationContext

    val pulseAudioBridge = PulseAudioBridge(appContext, sharedTmpDir, scope)
    val cameraBridge = CameraMjpegBridge(appContext, sharedTmpDir, scope)
    val notificationBridge = NotificationSocketBridge(appContext, sharedTmpDir, scope)
    val clipboardStorageBridge = ClipboardStorageBridge(appContext, sharedTmpDir, scope)
    val imeSocketBridge = ImeSocketBridge(sharedTmpDir, scope)

    private val gpuStatus = MutableStateFlow(
        BridgeItemStatus(
            name = GPU_BRIDGE_NAME,
            enabled = true,
            health = BridgeHealth.STOPPED,
            detail = "Awaiting launch"
        )
    )
    private val phantomWarning = MutableStateFlow<String?>(null)

    private val initialTelemetry = BridgeTelemetry(
        gpu = gpuStatus.value,
        audio = pulseAudioBridge.status.value,
        camera = cameraBridge.status.value,
        notifications = notificationBridge.status.value,
        clipboard = clipboardStorageBridge.status.value,
        phantomProcessWarning = phantomWarning.value
    )

    val telemetry: StateFlow<BridgeTelemetry> = combine(
        gpuStatus,
        pulseAudioBridge.status,
        cameraBridge.status,
        notificationBridge.status,
        clipboardStorageBridge.status
    ) { gpu, audio, camera, notifications, clipboard ->
        BridgeTelemetry(
            gpu = gpu,
            audio = audio,
            camera = camera,
            notifications = notifications,
            clipboard = clipboard,
            phantomProcessWarning = phantomWarning.value
        )
    }.combine(phantomWarning) { snapshot, warning ->
        snapshot.copy(phantomProcessWarning = warning)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = initialTelemetry
    )

    fun startEnabledBridges(lifecycleOwner: LifecycleOwner? = null) {
        if (!sharedTmpDir.exists()) {
            sharedTmpDir.mkdirs()
        }
        if (lifecycleOwner != null) {
            cameraBridge.attachLifecycleOwner(lifecycleOwner)
        }
        if (pulseAudioBridge.status.value.enabled) {
            pulseAudioBridge.start(audioConfig, audioCapabilities)
        }
        if (cameraBridge.status.value.enabled) {
            cameraBridge.start(lifecycleOwner, cameraBridge.currentConfig())
        }
        if (notificationBridge.status.value.enabled) {
            notificationBridge.start()
        }
        if (clipboardStorageBridge.status.value.enabled) {
            clipboardStorageBridge.start()
        }
        imeSocketBridge.start()
    }

    fun stopAll() {
        pulseAudioBridge.stop(enabled = pulseAudioBridge.status.value.enabled)
        cameraBridge.stop()
        notificationBridge.stop(enabled = notificationBridge.status.value.enabled)
        clipboardStorageBridge.stop(enabled = clipboardStorageBridge.status.value.enabled)
        imeSocketBridge.stop()
        gpuStatus.value = gpuStatus.value.copy(
            health = BridgeHealth.STOPPED,
            detail = "Session stopped"
        )
    }

    fun attachCameraLifecycleOwner(lifecycleOwner: LifecycleOwner?) {
        cameraBridge.attachLifecycleOwner(lifecycleOwner)
    }

    fun updateAudioConfig(config: AudioBridgeConfig, capabilities: AudioCapabilities? = null) {
        audioConfig = config
        if (capabilities != null) {
            audioCapabilities = capabilities
        }
    }

    // --- GPU status & toggle ---
    fun setGpuEnabled(enabled: Boolean) {
        val current = gpuStatus.value
        gpuStatus.value = current.copy(
            enabled = enabled,
            health = if (enabled) current.health else BridgeHealth.STOPPED,
            detail = if (enabled) "Acceleration enabled" else "Software fallback requested"
        )
    }

    fun updateGpuStatus(
        enabled: Boolean? = null,
        health: BridgeHealth? = null,
        detail: String? = null,
        endpoint: String? = null
    ) {
        val current = gpuStatus.value
        gpuStatus.value = current.copy(
            enabled = enabled ?: current.enabled,
            health = health ?: current.health,
            detail = detail ?: current.detail,
            endpoint = endpoint ?: current.endpoint
        )
    }

    // --- Audio controls ---
    fun startAudio(config: AudioBridgeConfig = audioConfig) {
        audioConfig = config
        pulseAudioBridge.start(config, audioCapabilities)
    }

    fun stopAudio() {
        pulseAudioBridge.stop(enabled = false)
    }

    fun restartAudio() {
        pulseAudioBridge.start(audioConfig, audioCapabilities)
    }

    fun setAudioEnabled(enabled: Boolean) {
        if (enabled) startAudio() else stopAudio()
    }

    // --- Camera controls ---
    fun startCamera(
        lifecycleOwner: LifecycleOwner? = null,
        config: CameraBridgeConfig = cameraBridge.currentConfig()
    ) {
        cameraBridge.start(lifecycleOwner, config)
    }

    fun stopCamera() {
        cameraBridge.stop()
    }

    fun setCameraEnabled(enabled: Boolean, lifecycleOwner: LifecycleOwner? = null) {
        if (enabled) startCamera(lifecycleOwner) else stopCamera()
    }

    fun toggleCameraLens(): Boolean = cameraBridge.toggleLensFacing()

    // --- Notification controls ---
    fun startNotifications() {
        notificationBridge.start()
    }

    fun stopNotifications() {
        notificationBridge.stop()
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        if (enabled) startNotifications() else stopNotifications()
    }

    // --- Clipboard & Storage controls ---
    fun startClipboardStorage() {
        clipboardStorageBridge.start()
    }

    fun stopClipboardStorage() {
        clipboardStorageBridge.stop()
    }

    fun setClipboardStorageEnabled(enabled: Boolean) {
        if (enabled) startClipboardStorage() else stopClipboardStorage()
    }

    fun setPhantomProcessWarning(warning: String?) {
        phantomWarning.value = warning
    }

    companion object {
        const val GPU_BRIDGE_NAME = "GPU Acceleration"
    }
}
