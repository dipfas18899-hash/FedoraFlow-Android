package org.fedoraflow.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.termux.x11.LorieApp
import org.fedoraflow.app.ai.FedoraFlowAiSupervisor
import org.fedoraflow.app.appfunctions.FedoraFlowAppFunctions
import org.fedoraflow.app.controller.FedoraFlowActionController
import org.fedoraflow.app.firebase.DiagnosticsUploader
import org.fedoraflow.app.firebase.RemoteConfigManager
import org.fedoraflow.app.service.X11HostService
import org.fedoraflow.app.updater.UpdateManager
import org.fedoraflow.core.bridges.BridgeManager
import org.fedoraflow.core.bridges.NotificationSocketBridge
import org.fedoraflow.core.display.FileWatchdogStateStore
import org.fedoraflow.core.display.RendererWatchdog
import org.fedoraflow.core.display.X11DisplayBridge
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.profiler.AndroidHardwareProfiler
import org.fedoraflow.core.runtime.FedoraRuntimeManager
import org.fedoraflow.core.runtime.RuntimePaths
import java.io.File

/**
 * Process-wide dependency graph for FedoraFlow wired directly to core modules.
 */
class AppContainer(private val app: FedoraFlowApp) {
    private val appContext = app.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    val paths: RuntimePaths = RuntimePaths.fromFilesDir(appContext.filesDir)
    val profiler: AndroidHardwareProfiler = AndroidHardwareProfiler(appContext)
    val runtimeManager: FedoraRuntimeManager = FedoraRuntimeManager(
        context = appContext,
        paths = paths
    )
    val bridgeManager: BridgeManager = BridgeManager(
        context = appContext,
        sharedTmpDir = paths.tmpDir
    )
    val watchdog: RendererWatchdog = RendererWatchdog(
        initialRequestedStack = profiler.loadCachedManifest()?.gpuStack ?: GpuStack.LLVMPIPE,
        stateStore = FileWatchdogStateStore(File(paths.configDir, WATCHDOG_STATE_FILENAME))
    )
    val displayBridge: X11DisplayBridge = profiler.loadCachedProfile()?.display.let { display ->
        X11DisplayBridge(
            initialRefreshRateHz = display?.refreshRateHz ?: DEFAULT_REFRESH_RATE_HZ,
            supportedRefreshRates = display?.supportedRefreshRates?.takeIf { it.isNotEmpty() }
                ?: X11DisplayBridge.REFRESH_RATE_PRESETS
        )
    }
    val updateManager: UpdateManager = UpdateManager(appContext)
    val remoteConfigManager: RemoteConfigManager = RemoteConfigManager(appContext)
    val diagnosticsUploader: DiagnosticsUploader = DiagnosticsUploader(appContext, paths.diagnosticsDir)
    val actionController: FedoraFlowActionController = FedoraFlowActionController(appContext, this)
    val appFunctions: FedoraFlowAppFunctions = FedoraFlowAppFunctions(actionController)
    val aiSupervisor: FedoraFlowAiSupervisor = FedoraFlowAiSupervisor(
        context = appContext,
        controller = actionController,
        remoteConfig = remoteConfigManager,
        diagnosticsUploader = diagnosticsUploader,
        profileProvider = { profiler.loadCachedProfile() },
        scriptHashesProvider = { runtimeManager.scriptStore.computeScriptHashes() }
    )

    init {
        // Connect Linux AT-SPI2 text-input focus events (/tmp/ime.sock) to Android soft keyboard (Gboard).
        bridgeManager.imeSocketBridge.setImeVisibilityListener { visible ->
            mainHandler.post {
                displayBridge.setKeyboardVisible(visible)
                app.setKeyboardVisibleOnActiveWindows(visible)
            }
        }
        runCatching { runtimeManager.ensureEditableScriptsSeeded(overwriteExisting = false) }
        remoteConfigManager.refreshAsync()
        Thread {
            runCatching { diagnosticsUploader.flushPendingReports() }
        }.start()
    }

    companion object {
        const val WATCHDOG_STATE_FILENAME = "watchdog_state.properties"
        const val LORIE_DOCUMENT_TAG = "fedoraflow"
        private const val DEFAULT_REFRESH_RATE_HZ = 60f
    }
}

/**
 * Extends [LorieApp] so vendored `:lorie` components (`com.termux.x11.MainActivity`,
 * `LorieApp.Receiver`, and `Prefs`) can safely cast `application` to `LorieApp`.
 */
class FedoraFlowApp : LorieApp() {

    val container: AppContainer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppContainer(this)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        installUncaughtExceptionDiagnostics()
    }

    private fun installUncaughtExceptionDiagnostics() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val c = container
                val status = c.actionController.getStatus()
                val report = c.diagnosticsUploader.buildReport(
                    failureCategory = "uncaught_exception_${thread.name}",
                    summary = throwable.message ?: throwable::class.java.simpleName,
                    deviceProfile = c.profiler.loadCachedProfile(),
                    activeRenderer = status.activeRendererMode,
                    activeScriptHashes = c.runtimeManager.scriptStore.computeScriptHashes(),
                    x11SocketStatus = if (status.x11SocketExists) "exists:${status.x11SocketPath}" else "missing:${status.x11SocketPath}",
                    x11Phase = status.x11Phase,
                    autoHealAttempts = c.aiSupervisor.repairStatus.value.attempt,
                    logs = c.actionController.getStageConsoleLogs(200),
                    throwable = throwable
                )
                c.diagnosticsUploader.recordAndUpload(report)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val sessionChannel = NotificationChannel(
            CHANNEL_SESSION_ID,
            getString(R.string.notification_channel_session),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the active Fedora ARM64 desktop session, hardware bridges, and update monitor running 24/7."
            setShowBadge(false)
        }

        val x11HostChannel = NotificationChannel(
            X11HostService.CHANNEL_ID,
            getString(R.string.notification_channel_x11_host),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps FedoraFlow's embedded Display :0 X11 server alive in the background."
            setShowBadge(false)
        }

        val guestChannel = NotificationChannel(
            CHANNEL_GUEST_ID,
            getString(R.string.notification_channel_guest),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications forwarded from Fedora Linux apps via D-Bus."
        }

        val updatesChannel = NotificationChannel(
            CHANNEL_UPDATES_ID,
            getString(R.string.notification_channel_updates),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifies when a newer FedoraFlow release is published on GitHub."
        }

        manager.createNotificationChannel(sessionChannel)
        manager.createNotificationChannel(x11HostChannel)
        manager.createNotificationChannel(guestChannel)
        manager.createNotificationChannel(updatesChannel)
    }

    companion object {
        const val CHANNEL_SESSION_ID = "fedoraflow_session"
        const val CHANNEL_GUEST_ID = NotificationSocketBridge.CHANNEL_ID
        const val CHANNEL_UPDATES_ID = "fedoraflow_updates"

        fun from(context: Context): FedoraFlowApp =
            context.applicationContext as FedoraFlowApp
    }
}
