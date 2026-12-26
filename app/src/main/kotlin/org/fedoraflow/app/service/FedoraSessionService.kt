package org.fedoraflow.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.fedoraflow.app.FedoraFlowApp
import org.fedoraflow.app.MainActivity
import org.fedoraflow.app.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM policy helper computing API-36-safe foreground service types.
 *
 * Android 14–16 throws [SecurityException] when starting a foreground service with
 * `camera` or `microphone` types without the matching runtime permissions granted.
 */
object SessionServicePolicy {
    fun computeForegroundServiceType(
        sdkInt: Int,
        hasCameraPermission: Boolean,
        hasRecordAudioPermission: Boolean
    ): Int {
        if (sdkInt < Build.VERSION_CODES.Q) return 0

        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        if (sdkInt >= Build.VERSION_CODES.R) {
            if (hasCameraPermission) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (hasRecordAudioPermission) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        return types
    }

    fun computeBaseServiceType(sdkInt: Int): Int {
        if (sdkInt < Build.VERSION_CODES.Q) return 0
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        return types
    }
}

/**
 * Foreground [LifecycleService] keeping the FedoraFlow session alive and providing a valid
 * [androidx.lifecycle.LifecycleOwner] for CameraX binding in [org.fedoraflow.core.bridges.BridgeManager].
 */
class FedoraSessionService : LifecycleService() {

    private val stopping = AtomicBoolean(false)
    private var notificationObserverStarted = false
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val container = FedoraFlowApp.from(this).container
        container.bridgeManager.attachCameraLifecycleOwner(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val container = FedoraFlowApp.from(this).container

        when (intent?.action) {
            ACTION_STOP -> {
                initiateShutdown()
                return START_NOT_STICKY
            }

            ACTION_REFRESH_FGS_TYPE -> {
                if (!stopping.get()) {
                    promoteForeground(container.runtimeManager.statusMessage.value)
                }
                return START_STICKY
            }

            ACTION_START, null -> {
                stopping.set(false)
                acquireWakeLock()
                promoteForeground(container.runtimeManager.statusMessage.value)
                container.bridgeManager.startEnabledBridges(this)
                container.updateManager.startPeriodicChecks()
                observeSessionStatus()
                return START_STICKY
            }

            else -> {
                promoteForeground(container.runtimeManager.statusMessage.value)
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        val container = FedoraFlowApp.from(this).container
        container.updateManager.stopPeriodicChecks()
        container.bridgeManager.attachCameraLifecycleOwner(null)
        super.onDestroy()
    }

    // Intentional 24/7 foreground-service WakeLock; released deterministically on ACTION_STOP or onDestroy.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(android.os.PowerManager::class.java) ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "FedoraFlow:SessionWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        }.onFailure { err ->
            Log.w(TAG, "Unable to acquire partial WakeLock: ${err.message}")
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun observeSessionStatus() {
        if (notificationObserverStarted) return
        notificationObserverStarted = true
        val container = FedoraFlowApp.from(this).container
        lifecycleScope.launch {
            combine(
                container.runtimeManager.stage,
                container.runtimeManager.statusMessage
            ) { stage, message ->
                "${stage.label} · $message"
            }.collect { contentText ->
                if (!stopping.get()) {
                    val manager = getSystemService(android.app.NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, buildNotification(contentText))
                }
            }
        }
    }

    private fun promoteForeground(contentText: String) {
        val notification = buildNotification(contentText)
        val hasCamera = hasPermission(Manifest.permission.CAMERA)
        val hasMic = hasPermission(Manifest.permission.RECORD_AUDIO)
        val desiredType = SessionServicePolicy.computeForegroundServiceType(
            sdkInt = Build.VERSION.SDK_INT,
            hasCameraPermission = hasCamera,
            hasRecordAudioPermission = hasMic
        )

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, desiredType)
        } catch (se: SecurityException) {
            Log.w(TAG, "Foreground start denied for type=$desiredType; retrying base type", se)
            val fallbackType = SessionServicePolicy.computeBaseServiceType(Build.VERSION.SDK_INT)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fallbackType)
            } catch (inner: SecurityException) {
                Log.e(TAG, "Unable to promote FedoraSessionService to foreground", inner)
            }
        } catch (ise: IllegalStateException) {
            Log.w(TAG, "Foreground service promotion blocked in current app state", ise)
        }
    }

    private fun initiateShutdown() {
        if (!stopping.compareAndSet(false, true)) return
        val container = FedoraFlowApp.from(this).container
        lifecycleScope.launch {
            runCatching { container.updateManager.stopPeriodicChecks() }
            runCatching { container.runtimeManager.stopSession() }
            runCatching { container.bridgeManager.stopAll() }
            runCatching { container.displayBridge.stopEmbeddedServer() }
            releaseWakeLock()
            ServiceCompat.stopForeground(this@FedoraSessionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            REQ_OPEN_APP,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FedoraSessionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP_SESSION,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, FedoraFlowApp.CHANNEL_SESSION_ID)
            .setSmallIcon(com.termux.x11.R.drawable.ic_x11_icon)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setColor(NOTIFICATION_ACCENT_COLOR)
            .setContentIntent(openPending)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val ACTION_START = "org.fedoraflow.app.action.START_SESSION"
        const val ACTION_STOP = "org.fedoraflow.app.action.STOP_SESSION"
        const val ACTION_REFRESH_FGS_TYPE = "org.fedoraflow.app.action.REFRESH_FGS_TYPE"

        private const val TAG = "FedoraSessionService"
        private const val NOTIFICATION_ID = 4401
        private const val REQ_OPEN_APP = 100
        private const val REQ_STOP_SESSION = 101
        private const val NOTIFICATION_ACCENT_COLOR = 0xFF4B83F0.toInt()

        fun start(context: Context) {
            val intent = Intent(context, FedoraSessionService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { err ->
                Log.w(TAG, "Failed to start FedoraSessionService: ${err.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FedoraSessionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.startService(intent)
            }.onFailure { err ->
                Log.w(TAG, "Failed to deliver ACTION_STOP: ${err.message}")
            }
        }

        fun refreshForegroundType(context: Context) {
            val intent = Intent(context, FedoraSessionService::class.java).apply {
                action = ACTION_REFRESH_FGS_TYPE
            }
            runCatching {
                context.startService(intent)
            }
        }
    }
}
