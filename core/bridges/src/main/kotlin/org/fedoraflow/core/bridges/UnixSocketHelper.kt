package org.fedoraflow.core.bridges

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import java.io.File
import java.io.IOException

/**
 * Shared helper for filesystem-namespace Unix domain sockets used across hardware bridges.
 */
internal object UnixSocketHelper {
    data class BoundServer(
        val path: File,
        val backingSocket: LocalSocket,
        val serverSocket: LocalServerSocket
    ) {
        fun closeQuietly() {
            // Wake any thread blocked in accept() with a best-effort non-fatal self-connect.
            runCatching {
                LocalSocket(LocalSocket.SOCKET_STREAM).use { wake ->
                    wake.connect(
                        LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
                    )
                }
            }
            runCatching { serverSocket.close() }
            runCatching { backingSocket.close() }
            runCatching { path.delete() }
        }
    }

    @Throws(IOException::class)
    fun bindFilesystemServer(socketFile: File, ownerOnlyMode: Int = 0b110_000_000): BoundServer {
        val parent = socketFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        if (socketFile.exists()) {
            socketFile.delete()
        }
        val backing = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            val address = LocalSocketAddress(
                socketFile.absolutePath,
                LocalSocketAddress.Namespace.FILESYSTEM
            )
            backing.bind(address)
            runCatching { Os.chmod(socketFile.absolutePath, ownerOnlyMode) }
            val server = LocalServerSocket(backing.fileDescriptor)
            return BoundServer(
                path = socketFile,
                backingSocket = backing,
                serverSocket = server
            )
        } catch (e: IOException) {
            runCatching { backing.close() }
            runCatching { socketFile.delete() }
            throw e
        }
    }
}
