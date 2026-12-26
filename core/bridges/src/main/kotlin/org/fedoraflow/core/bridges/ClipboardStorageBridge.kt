package org.fedoraflow.core.bridges

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.LocalSocket
import android.os.Environment
import android.os.SystemClock
import android.util.Log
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class ClipboardRequest(
    val action: String,
    val text: String? = null,
    val mimeType: String = "text/plain"
)

@Serializable
data class ClipboardResponse(
    val ok: Boolean,
    val event: String = "response",
    val text: String? = null,
    val hash: String? = null,
    val error: String? = null,
    val sharedFolders: Map<String, String>? = null
)

data class SharedFolderInfo(
    val name: String,
    val path: String,
    val accessible: Boolean,
    val writable: Boolean,
    val source: String
)

/**
 * Bidirectional Android <-> Fedora clipboard sync over `<sharedTmp>/clip.sock` (length-prefixed
 * UTF-8 JSON capped at 2 MiB) plus safe scoped-storage discovery for shared `Downloads` and
 * `Documents` folders.
 */
class ClipboardStorageBridge(
    private val context: Context,
    private val sharedTmpDir: File,
    private val scope: CoroutineScope
) {
    private val _status = MutableStateFlow(
        BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = true,
            health = BridgeHealth.STOPPED,
            detail = "Bidirectional clipboard + Downloads/Documents",
            endpoint = SOCKET_FILENAME
        )
    )
    val status: StateFlow<BridgeItemStatus> = _status.asStateFlow()

    private val _sharedFolders = MutableStateFlow<List<SharedFolderInfo>>(emptyList())
    val sharedFolders: StateFlow<List<SharedFolderInfo>> = _sharedFolders.asStateFlow()

    private val _latestClipboardText = MutableStateFlow<String?>(null)
    val latestClipboardText: StateFlow<String?> = _latestClipboardText.asStateFlow()

    val socketFile: File get() = File(sharedTmpDir, SOCKET_FILENAME)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val deduplicator = ClipboardDeduplicator(minIntervalMs = 150L)
    private val running = AtomicBoolean(false)
    private val clientSemaphore = Semaphore(MAX_CONCURRENT_CLIENTS)
    private val subscribers = CopyOnWriteArraySet<LocalSocket>()

    @Volatile
    private var server: UnixSocketHelper.BoundServer? = null

    private var serverJob: Job? = null
    private var clipboardManager: ClipboardManager? = null
    private val lifecycleLock = Any()

    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!running.get()) return@OnPrimaryClipChangedListener
        val text = readAndroidClipboardText() ?: return@OnPrimaryClipChangedListener
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIP_TEXT_BYTES) {
            Log.w(TAG, "Ignoring oversized Android clipboard entry")
            return@OnPrimaryClipChangedListener
        }
        val now = SystemClock.elapsedRealtime()
        if (!deduplicator.shouldAccept(text, now)) {
            return@OnPrimaryClipChangedListener
        }
        _latestClipboardText.value = text
        val hash = deduplicator.currentHash()
        broadcastToSubscribers(
            ClipboardResponse(
                ok = true,
                event = "clipboard_changed",
                text = text,
                hash = hash
            )
        )
        updateActiveStatus()
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (running.getAndSet(true)) return

            refreshSharedFolders()
            registerClipboardListenerOnMain()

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
            unregisterClipboardListenerOnMain()
            serverJob?.cancel()
            serverJob = null
            server?.closeQuietly()
            server = null
            closeAllSubscribers()

            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = enabled,
                health = BridgeHealth.STOPPED,
                detail = if (enabled) "Stopped" else "Disabled",
                endpoint = SOCKET_FILENAME
            )
        }
    }

    /**
     * Resolves safe scoped-storage `Downloads` and `Documents` locations. App-specific external
     * directories are always created and writable without broad storage permissions; public
     * folders are inspected non-destructively and reported only when readable.
     */
    fun refreshSharedFolders(): List<SharedFolderInfo> {
        val folders = mutableListOf<SharedFolderInfo>()
        val targets = listOf(
            "Downloads" to Environment.DIRECTORY_DOWNLOADS,
            "Documents" to Environment.DIRECTORY_DOCUMENTS
        )

        for ((label, envDir) in targets) {
            val appDir = runCatching { context.getExternalFilesDir(envDir) }.getOrNull()
            if (appDir != null) {
                runCatching { appDir.mkdirs() }
                folders += SharedFolderInfo(
                    name = "${label} (App Shared)",
                    path = appDir.absolutePath,
                    accessible = appDir.exists() && appDir.canRead(),
                    writable = appDir.exists() && appDir.canWrite(),
                    source = "app_external"
                )
            }

            @Suppress("DEPRECATION")
            val publicDir = runCatching {
                Environment.getExternalStoragePublicDirectory(envDir)
            }.getOrNull()
            if (publicDir != null) {
                val accessible = runCatching { publicDir.exists() && publicDir.canRead() }.getOrDefault(false)
                val writable = runCatching { publicDir.exists() && publicDir.canWrite() }.getOrDefault(false)
                folders += SharedFolderInfo(
                    name = "$label (Public)",
                    path = publicDir.absolutePath,
                    accessible = accessible,
                    writable = writable,
                    source = "public_storage"
                )
            }
        }

        _sharedFolders.value = folders
        if (running.get()) {
            updateActiveStatus()
        }
        return folders
    }

    fun pushToGuest(text: String) {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIP_TEXT_BYTES) return
        val now = SystemClock.elapsedRealtime()
        if (!deduplicator.shouldAccept(text, now)) return
        _latestClipboardText.value = text
        broadcastToSubscribers(
            ClipboardResponse(
                ok = true,
                event = "clipboard_changed",
                text = text,
                hash = deduplicator.currentHash()
            )
        )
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
        updateActiveStatus()

        try {
            while (scope.isActive && running.get()) {
                val client = try {
                    bound.serverSocket.accept()
                } catch (e: IOException) {
                    if (!running.get()) break
                    Log.w(TAG, "Accept error on clip.sock: ${e.message}")
                    continue
                }
                if (!running.get()) {
                    runCatching { client.close() }
                    break
                }
                if (!clientSemaphore.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                scope.launch(Dispatchers.IO) {
                    try {
                        handleClient(client)
                    } finally {
                        subscribers.remove(client)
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
            closeAllSubscribers()
        }
    }

    private fun handleClient(socket: LocalSocket) {
        try {
            socket.soTimeout = CLIENT_TIMEOUT_MS
            val input = socket.inputStream
            while (running.get()) {
                val rawBytes = NotificationProtocol.readFrame(input, MAX_CLIP_FRAME_BYTES) ?: break
                val requestText = String(rawBytes, Charsets.UTF_8)
                val request = json.decodeFromString(ClipboardRequest.serializer(), requestText)
                val response = processRequest(socket, request)
                writeResponse(socket, response)
                if (request.action.equals("subscribe", ignoreCase = true)) {
                    socket.soTimeout = 0
                }
            }
        } catch (_: EOFException) {
            // Peer disconnected
        } catch (e: ProtocolException) {
            Log.w(TAG, "Rejected malformed clipboard frame: ${e.message}")
            runCatching {
                writeResponse(socket, ClipboardResponse(ok = false, error = e.message))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Clipboard client error: ${e.message}")
        }
    }

    private fun processRequest(socket: LocalSocket, request: ClipboardRequest): ClipboardResponse {
        return when (request.action.lowercase()) {
            "get" -> {
                val text = readAndroidClipboardText() ?: _latestClipboardText.value.orEmpty()
                val hash = ClipboardDeduplicator.sha256Hex(text)
                ClipboardResponse(ok = true, text = text, hash = hash)
            }

            "set" -> {
                val text = request.text
                if (text == null) {
                    return ClipboardResponse(ok = false, error = "Missing text field")
                }
                if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIP_TEXT_BYTES) {
                    return ClipboardResponse(ok = false, error = "Clipboard text exceeds limit")
                }
                val now = SystemClock.elapsedRealtime()
                val accepted = deduplicator.shouldAccept(text, now)
                if (accepted) {
                    _latestClipboardText.value = text
                    writeAndroidClipboardTextOnMain(text)
                }
                ClipboardResponse(
                    ok = true,
                    text = text,
                    hash = ClipboardDeduplicator.sha256Hex(text)
                )
            }

            "subscribe" -> {
                subscribers.add(socket)
                val current = readAndroidClipboardText() ?: _latestClipboardText.value
                ClipboardResponse(
                    ok = true,
                    event = "subscribed",
                    text = current,
                    hash = current?.let { ClipboardDeduplicator.sha256Hex(it) }
                )
            }

            "list_shared" -> {
                val map = refreshSharedFolders()
                    .filter { it.accessible }
                    .associate { it.name to it.path }
                ClipboardResponse(ok = true, sharedFolders = map)
            }

            else -> ClipboardResponse(ok = false, error = "Unsupported action: ${request.action}")
        }
    }

    private fun writeResponse(socket: LocalSocket, response: ClipboardResponse) {
        val bytes = json.encodeToString(ClipboardResponse.serializer(), response)
            .toByteArray(Charsets.UTF_8)
        val frame = NotificationProtocol.encodeRawJsonFrame(bytes)
        synchronized(socket) {
            socket.outputStream.write(frame)
            socket.outputStream.flush()
        }
    }

    private fun broadcastToSubscribers(response: ClipboardResponse) {
        if (subscribers.isEmpty()) return
        val bytes = json.encodeToString(ClipboardResponse.serializer(), response)
            .toByteArray(Charsets.UTF_8)
        val frame = NotificationProtocol.encodeRawJsonFrame(bytes)
        val dead = mutableListOf<LocalSocket>()
        for (client in subscribers) {
            try {
                synchronized(client) {
                    client.outputStream.write(frame)
                    client.outputStream.flush()
                }
            } catch (_: IOException) {
                dead += client
            }
        }
        dead.forEach {
            subscribers.remove(it)
            runCatching { it.close() }
        }
    }

    private fun closeAllSubscribers() {
        val snapshot = subscribers.toList()
        subscribers.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    private fun registerClipboardListenerOnMain() {
        ContextCompat.getMainExecutor(context).execute {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboardManager = manager
            runCatching { manager?.addPrimaryClipChangedListener(clipChangedListener) }
        }
    }

    private fun unregisterClipboardListenerOnMain() {
        ContextCompat.getMainExecutor(context).execute {
            runCatching { clipboardManager?.removePrimaryClipChangedListener(clipChangedListener) }
        }
    }

    private fun readAndroidClipboardText(): String? {
        return runCatching {
            val manager = clipboardManager
                ?: context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return null
            val clip = manager.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).coerceToText(context)?.toString()
        }.getOrNull()
    }

    private fun writeAndroidClipboardTextOnMain(text: String) {
        ContextCompat.getMainExecutor(context).execute {
            runCatching {
                val manager = clipboardManager
                    ?: context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@execute
                // Re-record hash right before applying so listener echo is guaranteed suppressed.
                deduplicator.recordHash(text, SystemClock.elapsedRealtime())
                val clip = ClipData.newPlainText("FedoraFlow", text)
                manager.setPrimaryClip(clip)
            }.onFailure { err ->
                Log.w(TAG, "Failed writing Android clipboard: ${err.message}")
            }
        }
    }

    private fun updateActiveStatus() {
        val accessibleCount = _sharedFolders.value.count { it.accessible }
        _status.value = BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = running.get(),
            health = BridgeHealth.ACTIVE,
            detail = "Listening · $accessibleCount shared folder(s)",
            endpoint = SOCKET_FILENAME
        )
    }

    companion object {
        const val BRIDGE_NAME = "Clipboard & Storage Sync"
        const val SOCKET_FILENAME = "clip.sock"
        private const val TAG = "ClipboardStorageBridge"
        private const val MAX_CLIP_TEXT_BYTES = 512 * 1024
        private const val MAX_CLIP_FRAME_BYTES = 1024 * 1024
        private const val MAX_CONCURRENT_CLIENTS = 16
        private const val CLIENT_TIMEOUT_MS = 15_000
    }
}
