package org.fedoraflow.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.fedoraflow.app.FedoraFlowApp
import org.fedoraflow.app.MainActivity
import org.fedoraflow.app.R
import org.fedoraflow.core.display.GpuAcceleratorConfig
import org.fedoraflow.core.display.X11ConnectionPhase
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuStack
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated low-priority foreground service hosting FedoraFlow's embedded Termux:X11 (`:lorie`)
 * Display `:0` server automatically on app launch.
 *
 * Guarantees:
 * - Exclusively owns FedoraFlow's embedded X11 host (never launches external `com.termux.x11`).
 * - Always clears stale `${filesDir}/usr/tmp/.X0-lock` and `.X11-unix/X0` before start and on stop.
 * - Runs pre-flight binary/library checks and prints exact missing paths into Stage Console.
 * - Polls Display `:0` Unix socket readiness (`STANDBY -> STARTING_X11 -> CONNECTING -> CONNECTED`).
 * - On GPU renderer failure, kills the failed helper cleanly, switches to `llvmpipe`
 *   (`LIBGL_ALWAYS_SOFTWARE=1`, `GALLIUM_DRIVER=llvmpipe`), and restarts **at most once** per
 *   launch cycle to eliminate crash/exit-127 loops.
 */
class X11HostService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopping = AtomicBoolean(false)
    private val softwareRestartAttempted = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        _isServiceRunning.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val cleanLocks = intent?.getBooleanExtra(EXTRA_CLEAN_LOCKS, true) ?: true
        val forceSoftware = intent?.getBooleanExtra(EXTRA_FORCE_SOFTWARE, false) ?: false

        when (action) {
            ACTION_STOP -> {
                shutdownHost()
                return START_NOT_STICKY
            }

            ACTION_RESTART -> {
                stopping.set(false)
                softwareRestartAttempted.set(false)
                promoteForeground("Restarting embedded X11 (:0)…")
                serviceScope.launch {
                    launchEmbeddedX11(cleanLocks = cleanLocks, forceSoftware = forceSoftware)
                }
                return START_STICKY
            }

            ACTION_RETRY_SOFTWARE -> {
                stopping.set(false)
                promoteForeground("Switching X11 renderer to llvmpipe…")
                serviceScope.launch {
                    launchEmbeddedX11(cleanLocks = true, forceSoftware = true)
                }
                return START_STICKY
            }

            ACTION_START -> {
                stopping.set(false)
                promoteForeground("Embedded X11 host active (:0)")
                serviceScope.launch {
                    val container = FedoraFlowApp.from(this@X11HostService).container
                    if (!container.displayBridge.state.value.serverRunning) {
                        softwareRestartAttempted.set(false)
                        launchEmbeddedX11(cleanLocks = cleanLocks, forceSoftware = forceSoftware)
                    }
                }
                return START_STICKY
            }

            else -> {
                promoteForeground("Embedded X11 host standby")
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        _isServiceRunning.value = false
        val container = FedoraFlowApp.from(this).container
        container.displayBridge.stopEmbeddedServer(sharedTmpDir = container.paths.tmpDir, cleanLocks = true)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun launchEmbeddedX11(cleanLocks: Boolean, forceSoftware: Boolean) {
        val container = FedoraFlowApp.from(this).container
        val log: (String) -> Unit = { line ->
            container.runtimeManager.logExternal(line)
            Log.i(TAG, line)
        }

        container.paths.ensureDirectories()
        val xkbRoot = resolveXkbConfigRoot(container.paths.rootfsDir)
        if (xkbRoot == null) {
            container.displayBridge.setConnectionPhase(
                X11ConnectionPhase.STANDBY,
                "Waiting for Fedora rootfs XKB keymaps before starting :0",
                socketReady = false
            )
            updateNotification("X11 host standby (awaiting Fedora setup)")
            log("[x11-host] Deferred X11 start: XKB keymaps not installed yet.")
            return
        }

        val manifest = container.profiler.loadCachedManifest()
        val targetStack = when {
            forceSoftware -> GpuStack.LLVMPIPE
            container.watchdog.state.value.fallbackActive -> GpuStack.LLVMPIPE
            manifest != null -> manifest.gpuStack
            else -> GpuStack.LLVMPIPE
        }

        val remoteEnv = container.remoteConfigManager.parseVirglAngleEnvOverrides()
        val baseManifest = manifest ?: DriverManifest(
            runtimeMode = org.fedoraflow.core.model.RuntimeMode.PROOT,
            runtimeReason = "Fallback default manifest",
            gpuStack = targetStack,
            gpuReason = "Default",
            preferredThreads = 4,
            envVars = emptyMap(),
            x11Args = listOf(":0", "-ac", "-br"),
            audioConfig = org.fedoraflow.core.model.AudioBridgeConfig(),
            vmMemoryMiB = 2048
        )
        val mergedManifest = if (targetStack == GpuStack.VIRGL_ANGLE && remoteEnv.isNotEmpty()) {
            baseManifest.copy(envVars = baseManifest.envVars + remoteEnv)
        } else {
            baseManifest
        }

        val launchConfig = GpuAcceleratorConfig.resolve(
            manifest = mergedManifest,
            gpuOverride = targetStack,
            sharedTmpDir = container.paths.tmpDir.absolutePath,
            xkbConfigRoot = xkbRoot.absolutePath
        )

        val started = container.displayBridge.startEmbeddedServerSubprocess(
            context = this,
            launchConfig = launchConfig,
            sharedTmpDir = container.paths.tmpDir,
            xkbConfigRoot = xkbRoot,
            runtimeLibDir = container.paths.runtimeLibDir,
            cleanLocksFirst = cleanLocks,
            onOutputLine = log,
            onExit = { code ->
                handleServerExit(
                    code = code,
                    activeStack = targetStack,
                    log = log
                )
            }
        )

        if (!started) {
            container.watchdog.reportInitFailure("X11 host failed pre-flight or launch")
            updateNotification("X11 host error — tap to inspect logs")
            return
        }

        updateNotification("Starting Display :0 (${launchConfig.effectiveStack.displayName})…")
        val socketReady = container.displayBridge.awaitX11SocketReady(
            sharedTmpDir = container.paths.tmpDir,
            displayNumber = 0,
            timeoutMs = SOCKET_WAIT_TIMEOUT_MS
        )

        if (socketReady) {
            container.watchdog.reportSuccess(launchConfig.effectiveStack.displayName)
            updateNotification("Display :0 ready (${launchConfig.effectiveStack.displayName})")
            log("[x11-host] Display :0 socket accepted connections.")
        } else if (!stopping.get()) {
            log("[x11-host] ERROR: Display :0 socket did not become ready within ${SOCKET_WAIT_TIMEOUT_MS}ms")
            if (targetStack != GpuStack.LLVMPIPE && softwareRestartAttempted.compareAndSet(false, true)) {
                log("[x11-host] Killing failed ${targetStack.displayName} helper and retrying once with llvmpipe...")
                container.watchdog.reportInitFailure("Display :0 socket timeout on ${targetStack.displayName}")
                container.displayBridge.stopEmbeddedServer(sharedTmpDir = container.paths.tmpDir, cleanLocks = true)
                launchEmbeddedX11(cleanLocks = true, forceSoftware = true)
            } else {
                container.watchdog.reportInitFailure("Display :0 socket timeout")
                updateNotification("X11 socket timeout on :0")
            }
        }
    }

    private fun handleServerExit(
        code: Int,
        activeStack: GpuStack,
        log: (String) -> Unit
    ) {
        if (stopping.get() || code == 0) {
            return
        }
        log("[x11-host] Embedded X11 exited abnormally (code/signal $code) on stack=${activeStack.name}")
        containerRef()?.watchdog?.reportCrash("X11 server exited abnormally", code)

        // Single clean software fallback retry only when a hardware GPU stack failed.
        // Never loop endlessly on missing binaries/libs (code 127 after preflight failure).
        if (activeStack != GpuStack.LLVMPIPE && softwareRestartAttempted.compareAndSet(false, true)) {
            log("[x11-host] GPU bridge failed; cleaning locks and performing one clean llvmpipe restart...")
            serviceScope.launch {
                val container = containerRef() ?: return@launch
                container.displayBridge.stopEmbeddedServer(sharedTmpDir = container.paths.tmpDir, cleanLocks = true)
                launchEmbeddedX11(cleanLocks = true, forceSoftware = true)
            }
            return
        }

        updateNotification("X11 exited (code $code) — Auto-Heal ready")
        containerRef()?.let { container ->
            if (container.aiSupervisor.autoHealEnabled.value) {
                serviceScope.launch {
                    container.aiSupervisor.onFailureDetected(
                        trigger = "x11_exit_$code",
                        errorSummary = "X11 server exited abnormally (code/signal $code) on ${activeStack.displayName}"
                    )
                }
            }
        }
    }

    private fun shutdownHost() {
        if (!stopping.compareAndSet(false, true)) return
        val container = FedoraFlowApp.from(this).container
        container.displayBridge.stopEmbeddedServer(sharedTmpDir = container.paths.tmpDir, cleanLocks = true)
        container.runtimeManager.logExternal("[x11-host] Stopped embedded X11 server and cleared Display :0 locks.")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun resolveXkbConfigRoot(rootfsDir: File): File? = listOf(
        File(rootfsDir, "usr/share/X11/xkb"),
        File(rootfsDir, "usr/share/xkeyboard-config-2"),
        File("/usr/share/X11/xkb")
    ).firstOrNull { it.isDirectory && it.canRead() }

    private fun containerRef() = runCatching { FedoraFlowApp.from(this).container }.getOrNull()

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_x11_host),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps FedoraFlow's embedded Display :0 X11 server alive in the background."
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun promoteForeground(text: String) {
        val notification = buildNotification(text)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to promote X11HostService to foreground: ${t.message}")
        }
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, X11HostService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.termux.x11.R.drawable.ic_x11_icon)
            .setContentTitle("FedoraFlow X11 Host")
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setColor(0xFF4B83F0.toInt())
            .setContentIntent(openPending)
            .addAction(0, "Stop X11", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "fedoraflow_x11_host"
        const val ACTION_START = "org.fedoraflow.app.x11.START"
        const val ACTION_RESTART = "org.fedoraflow.app.x11.RESTART"
        const val ACTION_STOP = "org.fedoraflow.app.x11.STOP"
        const val ACTION_RETRY_SOFTWARE = "org.fedoraflow.app.x11.RETRY_SOFTWARE"
        const val EXTRA_CLEAN_LOCKS = "clean_locks"
        const val EXTRA_FORCE_SOFTWARE = "force_software"

        private const val NOTIFICATION_ID = 4402
        private const val REQ_OPEN = 110
        private const val REQ_STOP = 111
        private const val SOCKET_WAIT_TIMEOUT_MS = 10_000L
        private const val TAG = "X11HostService"

        private val _isServiceRunning = MutableStateFlow(false)
        val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

        fun start(context: Context, cleanLocks: Boolean = true, forceSoftware: Boolean = false) {
            val intent = Intent(context, X11HostService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CLEAN_LOCKS, cleanLocks)
                putExtra(EXTRA_FORCE_SOFTWARE, forceSoftware)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "X11HostService start skipped: ${it.message}") }
        }

        fun restart(context: Context, cleanLocks: Boolean = true, forceSoftware: Boolean = false) {
            val intent = Intent(context, X11HostService::class.java).apply {
                action = ACTION_RESTART
                putExtra(EXTRA_CLEAN_LOCKS, cleanLocks)
                putExtra(EXTRA_FORCE_SOFTWARE, forceSoftware)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "X11HostService restart skipped: ${it.message}") }
        }

        fun retrySoftware(context: Context) {
            val intent = Intent(context, X11HostService::class.java).apply {
                action = ACTION_RETRY_SOFTWARE
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "X11HostService software retry skipped: ${it.message}") }
        }

        fun stop(context: Context) {
            val intent = Intent(context, X11HostService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
