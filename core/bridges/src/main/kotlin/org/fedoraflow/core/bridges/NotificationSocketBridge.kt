package org.fedoraflow.core.bridges

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.LocalSocket
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Receives length-prefixed UTF-8 JSON notifications over `<sharedTmp>/notify.sock` from the
 * guest `fedoraflow_notify_daemon.py` D-Bus service and posts native Android notifications.
 */
class NotificationSocketBridge(
    private val context: Context,
    private val sharedTmpDir: File,
    private val scope: CoroutineScope
) {
    private val _status = MutableStateFlow(
        BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = true,
            health = BridgeHealth.STOPPED,
            detail = "org.freedesktop.Notifications",
            endpoint = SOCKET_FILENAME
        )
    )
    val status: StateFlow<BridgeItemStatus> = _status.asStateFlow()

    val socketFile: File get() = File(sharedTmpDir, SOCKET_FILENAME)

    private val running = AtomicBoolean(false)
    private val nextNotificationId = AtomicInteger(NOTIFICATION_ID_BASE)
    private val deliveredCount = AtomicInteger(0)
    private val clientSemaphore = Semaphore(MAX_CONCURRENT_CLIENTS)

    @Volatile
    private var server: UnixSocketHelper.BoundServer? = null

    private var serverJob: Job? = null
    private val lifecycleLock = Any()

    fun start() {
        synchronized(lifecycleLock) {
            if (running.getAndSet(true)) return
            ensureNotificationChannel()

            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = true,
                health = BridgeHealth.STARTING,
                detail = "Opening $SOCKET_FILENAME",
                endpoint = SOCKET_FILENAME
            )

            serverJob = scope.launch(Dispatchers.IO) {
                acceptLoop()
            }
        }
    }

    fun stop(enabled: Boolean = false) {
        synchronized(lifecycleLock) {
            if (!running.getAndSet(false)) {
                _status.value = _status.value.copy(
                    enabled = enabled,
                    health = BridgeHealth.STOPPED,
                    detail = if (enabled) "Stopped" else "Disabled"
                )
                return
            }
            serverJob?.cancel()
            serverJob = null
            server?.closeQuietly()
            server = null
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = enabled,
                health = BridgeHealth.STOPPED,
                detail = if (enabled) "Stopped" else "Disabled",
                endpoint = SOCKET_FILENAME
            )
        }
    }

    private suspend fun acceptLoop() {
        val bound = try {
            UnixSocketHelper.bindFilesystemServer(socketFile)
        } catch (e: IOException) {
            running.set(false)
            Log.e(TAG, "Failed binding $socketFile", e)
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = false,
                health = BridgeHealth.ERROR,
                detail = "Socket bind failed: ${e.message}",
                endpoint = SOCKET_FILENAME
            )
            return
        }

        server = bound
        updatePermissionAwareStatus()

        try {
            while (scope.isActive && running.get()) {
                val client = try {
                    bound.serverSocket.accept()
                } catch (e: IOException) {
                    if (!running.get()) break
                    Log.w(TAG, "Accept error on notify.sock: ${e.message}")
                    continue
                }
                if (!running.get()) {
                    runCatching { client.close() }
                    break
                }
                if (!clientSemaphore.tryAcquire()) {
                    Log.w(TAG, "Dropping notification client: concurrency limit reached")
                    runCatching { client.close() }
                    continue
                }
                scope.launch(Dispatchers.IO) {
                    try {
                        handleClient(client)
                    } finally {
                        runCatching { client.close() }
                        clientSemaphore.release()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            bound.closeQuietly()
            if (server === bound) {
                server = null
            }
        }
    }

    private fun handleClient(socket: LocalSocket) {
        try {
            socket.soTimeout = CLIENT_TIMEOUT_MS
            val input = socket.inputStream
            while (running.get()) {
                val payload = NotificationProtocol.decodeFrame(input) ?: break
                postNotification(payload)
            }
        } catch (_: EOFException) {
            // Peer closed mid-frame
        } catch (e: ProtocolException) {
            Log.w(TAG, "Rejected malformed notification frame: ${e.message}")
            _status.value = _status.value.copy(
                health = BridgeHealth.DEGRADED,
                detail = "Rejected frame: ${e.message?.take(80)}"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notification client error: ${e.message}")
        }
    }

    private fun postNotification(payload: GuestNotificationPayload) {
        if (!canPostNotifications()) {
            updatePermissionAwareStatus()
            return
        }

        val title = payload.title.ifBlank { payload.appName.ifBlank { "Fedora" } }
        val appLabel = payload.appName.ifBlank { "Fedora" }
        val body = payload.body

        val priority = when (payload.urgency.coerceIn(0, 2)) {
            0 -> NotificationCompat.PRIORITY_LOW
            2 -> NotificationCompat.PRIORITY_HIGH
            else -> NotificationCompat.PRIORITY_DEFAULT
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setSubText(appLabel)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(priority)
            .setAutoCancel(true)

        decodeIconBitmap(payload.iconBase64)?.let { bitmap ->
            builder.setLargeIcon(bitmap)
        }

        val timeoutMs = payload.expireTimeoutMs
        if (timeoutMs != null && timeoutMs > 0) {
            builder.setTimeoutAfter(timeoutMs.toLong())
        }

        val id = payload.replacesId?.takeIf { it > 0 } ?: nextNotificationId.getAndIncrement()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            updatePermissionAwareStatus()
            return
        }
        try {
            NotificationManagerCompat.from(context).notify(id, builder.build())
            val count = deliveredCount.incrementAndGet()
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = running.get(),
                health = BridgeHealth.ACTIVE,
                detail = "Listening · $count delivered",
                endpoint = SOCKET_FILENAME
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS denied while posting notification", e)
            updatePermissionAwareStatus()
        }
    }

    private fun decodeIconBitmap(iconBase64: String?): Bitmap? {
        val raw = NotificationProtocol.decodeIconBytes(iconBase64, maxDecodedBytes = MAX_ICON_BYTES)
            ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (
                bounds.outWidth / sampleSize > MAX_ICON_DIM_PX ||
                bounds.outHeight / sampleSize > MAX_ICON_DIM_PX
            ) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureNotificationChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Fedora Desktop Notifications",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications forwarded from Fedora Linux apps via D-Bus"
        }
        manager.createNotificationChannel(channel)
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun updatePermissionAwareStatus() {
        if (!running.get()) return
        if (!canPostNotifications()) {
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = true,
                health = BridgeHealth.DEGRADED,
                detail = "POST_NOTIFICATIONS permission required",
                endpoint = SOCKET_FILENAME
            )
        } else {
            val count = deliveredCount.get()
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = true,
                health = BridgeHealth.ACTIVE,
                detail = if (count > 0) "Listening · $count delivered" else "Listening (org.freedesktop.Notifications)",
                endpoint = SOCKET_FILENAME
            )
        }
    }

    companion object {
        const val BRIDGE_NAME = "Notification Bridge (D-Bus)"
        const val SOCKET_FILENAME = "notify.sock"
        const val CHANNEL_ID = "fedoraflow_guest"
        private const val TAG = "NotificationSocketBridge"
        private const val NOTIFICATION_ID_BASE = 10_000
        private const val CLIENT_TIMEOUT_MS = 10_000
        private const val MAX_CONCURRENT_CLIENTS = 16
        private const val MAX_ICON_BYTES = 1024 * 1024
        private const val MAX_ICON_DIM_PX = 192
    }
}
