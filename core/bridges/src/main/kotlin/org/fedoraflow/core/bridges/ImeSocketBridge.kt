package org.fedoraflow.core.bridges

import android.net.LocalSocket
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Listens on `<sharedTmp>/ime.sock` for newline-delimited `"SHOW"` / `"HIDE"` signals emitted
 * by the guest AT-SPI2 focus watcher (`fedoraflow_ime_helper.py`), triggering Android's soft
 * keyboard (Gboard) automatically when a text input field inside a Linux app gains focus.
 */
class ImeSocketBridge(
    private val sharedTmpDir: File,
    private val scope: CoroutineScope
) {
    val socketFile: File get() = File(sharedTmpDir, SOCKET_FILENAME)

    private val running = AtomicBoolean(false)

    @Volatile
    private var server: UnixSocketHelper.BoundServer? = null

    @Volatile
    private var listener: ((Boolean) -> Unit)? = null

    private var serverJob: Job? = null

    fun setImeVisibilityListener(callback: ((Boolean) -> Unit)?) {
        listener = callback
    }

    fun start() {
        if (running.getAndSet(true)) return
        serverJob = scope.launch(Dispatchers.IO) {
            acceptLoop()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        serverJob?.cancel()
        serverJob = null
        server?.closeQuietly()
        server = null
    }

    private suspend fun acceptLoop() {
        val bound = try {
            UnixSocketHelper.bindFilesystemServer(socketFile)
        } catch (e: IOException) {
            running.set(false)
            Log.w(TAG, "Failed binding $socketFile: ${e.message}")
            return
        }
        server = bound
        try {
            while (scope.isActive && running.get()) {
                val client = try {
                    bound.serverSocket.accept()
                } catch (e: IOException) {
                    if (!running.get()) break
                    continue
                }
                scope.launch(Dispatchers.IO) {
                    handleClient(client)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            bound.closeQuietly()
            if (server === bound) server = null
        }
    }

    private fun handleClient(socket: LocalSocket) {
        try {
            socket.use { s ->
                s.soTimeout = 2_000
                BufferedReader(InputStreamReader(s.inputStream, Charsets.UTF_8)).use { reader ->
                    val line = reader.readLine()?.trim()?.uppercase() ?: return
                    when (parseImeCommand(line)) {
                        true -> listener?.invoke(true)
                        false -> listener?.invoke(false)
                        null -> Unit
                    }
                }
            }
        } catch (_: IOException) {
            // Transient client close
        }
    }

    companion object {
        const val SOCKET_FILENAME = "ime.sock"
        private const val TAG = "ImeSocketBridge"

        fun parseImeCommand(raw: String): Boolean? = when (raw.trim().uppercase()) {
            "SHOW" -> true
            "HIDE" -> false
            else -> null
        }
    }
}
