package org.fedoraflow.core.bridges

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.LocalSocket
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class CameraBridgeConfig(
    val maxWidth: Int = 1280,
    val maxHeight: Int = 720,
    val jpegQuality: Int = 75,
    val maxFps: Int = 24,
    val useFrontCamera: Boolean = true
)

/**
 * Exposes Android camera frames on demand as an MJPEG stream over `<sharedTmp>/camera.sock`.
 * CameraX `ImageAnalysis` is only bound while at least one guest client is connected, releasing
 * camera hardware immediately when clients disconnect.
 */
class CameraMjpegBridge(
    private val context: Context,
    private val sharedTmpDir: File,
    private val scope: CoroutineScope
) {
    private val _status = MutableStateFlow(
        BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = false,
            health = BridgeHealth.STOPPED,
            detail = "On-demand Unix socket",
            endpoint = SOCKET_FILENAME
        )
    )
    val status: StateFlow<BridgeItemStatus> = _status.asStateFlow()

    val socketFile: File get() = File(sharedTmpDir, SOCKET_FILENAME)

    private val clients = CopyOnWriteArraySet<ClientSession>()
    private val running = AtomicBoolean(false)
    private val cameraBound = AtomicBoolean(false)

    @Volatile
    private var config: CameraBridgeConfig = CameraBridgeConfig()

    fun currentConfig(): CameraBridgeConfig = config

    @Volatile
    private var lifecycleOwner: LifecycleOwner? = null

    @Volatile
    private var server: UnixSocketHelper.BoundServer? = null

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var imageAnalysis: ImageAnalysis? = null

    @Volatile
    private var lastFrameSentAtMs: Long = 0L

    private var serverJob: Job? = null
    private var analysisExecutor: ExecutorService? = null
    private val lifecycleLock = Any()

    fun attachLifecycleOwner(owner: LifecycleOwner?) {
        lifecycleOwner = owner
        if (owner == null) {
            unbindCameraOnMain()
        } else if (running.get() && clients.isNotEmpty() && !cameraBound.get()) {
            bindCameraOnMain()
        }
    }

    fun start(
        owner: LifecycleOwner? = lifecycleOwner,
        bridgeConfig: CameraBridgeConfig = config
    ) {
        synchronized(lifecycleLock) {
            if (owner != null) {
                lifecycleOwner = owner
            }
            config = bridgeConfig.copy(
                jpegQuality = bridgeConfig.jpegQuality.coerceIn(20, 95),
                maxFps = bridgeConfig.maxFps.coerceIn(1, 60)
            )
            if (running.getAndSet(true)) {
                updateIdleOrStreamingStatus()
                return
            }

            analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "FedoraFlowCameraAnalysis").apply { isDaemon = true }
            }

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

    fun stop() {
        synchronized(lifecycleLock) {
            if (!running.getAndSet(false)) {
                _status.value = _status.value.copy(
                    enabled = false,
                    health = BridgeHealth.STOPPED,
                    detail = "Disabled"
                )
                return
            }
            serverJob?.cancel()
            serverJob = null
            server?.closeQuietly()
            server = null
            closeAllClients()
            unbindCameraOnMain()
            analysisExecutor?.shutdownNow()
            analysisExecutor = null

            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = false,
                health = BridgeHealth.STOPPED,
                detail = "Disabled",
                endpoint = SOCKET_FILENAME
            )
        }
    }

    fun setLensFacing(useFrontCamera: Boolean) {
        config = config.copy(useFrontCamera = useFrontCamera)
        if (running.get() && clients.isNotEmpty()) {
            bindCameraOnMain()
        } else {
            updateIdleOrStreamingStatus()
        }
    }

    fun toggleLensFacing(): Boolean {
        val next = !config.useFrontCamera
        setLensFacing(next)
        return next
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
        updateIdleOrStreamingStatus()

        try {
            while (scope.isActive && running.get()) {
                val clientSocket = try {
                    bound.serverSocket.accept()
                } catch (e: IOException) {
                    if (!running.get()) break
                    Log.w(TAG, "Accept error on camera.sock: ${e.message}")
                    continue
                }
                if (!running.get()) {
                    runCatching { clientSocket.close() }
                    break
                }
                handleClientConnected(clientSocket)
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            bound.closeQuietly()
            if (server === bound) {
                server = null
            }
            closeAllClients()
            unbindCameraOnMain()
        }
    }

    private fun handleClientConnected(socket: LocalSocket) {
        if (!hasCameraPermission()) {
            Log.w(TAG, "Camera client rejected: CAMERA permission not granted")
            runCatching { socket.close() }
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = running.get(),
                health = BridgeHealth.ERROR,
                detail = "CAMERA permission required",
                endpoint = SOCKET_FILENAME
            )
            return
        }

        if (lifecycleOwner == null) {
            Log.w(TAG, "Camera client rejected: no LifecycleOwner attached")
            runCatching { socket.close() }
            _status.value = BridgeItemStatus(
                name = BRIDGE_NAME,
                enabled = running.get(),
                health = BridgeHealth.DEGRADED,
                detail = "Waiting for LifecycleOwner to bind CameraX",
                endpoint = SOCKET_FILENAME
            )
            return
        }

        if (clients.size >= MAX_CLIENTS) {
            Log.w(TAG, "Camera client rejected: max clients ($MAX_CLIENTS) reached")
            runCatching { socket.close() }
            return
        }

        val session = try {
            val out = socket.outputStream
            out.write(MjpegFrameFormatter.httpHeader())
            out.flush()
            ClientSession(socket, out)
        } catch (e: IOException) {
            runCatching { socket.close() }
            return
        }

        clients.add(session)
        Log.i(TAG, "Camera client connected (total=${clients.size})")

        if (clients.size == 1) {
            bindCameraOnMain()
        }
        updateIdleOrStreamingStatus()

        // Monitor input stream for EOF so camera hardware is released even if no frame write fails yet.
        scope.launch(Dispatchers.IO) {
            try {
                val input = socket.inputStream
                val discard = ByteArray(1024)
                while (running.get() && !session.closed.get()) {
                    val read = input.read(discard)
                    if (read < 0) break
                }
            } catch (_: IOException) {
                // Client disconnected
            } finally {
                disconnectClient(session)
            }
        }
    }

    private fun disconnectClient(session: ClientSession) {
        session.closeQuietly()
        val removed = clients.remove(session)
        if (!removed) return
        Log.i(TAG, "Camera client disconnected (remaining=${clients.size})")
        if (clients.isEmpty()) {
            unbindCameraOnMain()
        }
        if (running.get()) {
            updateIdleOrStreamingStatus()
        }
    }

    private fun closeAllClients() {
        val snapshot = clients.toList()
        clients.clear()
        snapshot.forEach { it.closeQuietly() }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun bindCameraOnMain() {
        val owner = lifecycleOwner ?: return
        val executor = analysisExecutor ?: return
        val currentConfig = config
        val mainExecutor = ContextCompat.getMainExecutor(context)

        mainExecutor.execute {
            if (!running.get() || clients.isEmpty()) return@execute
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    if (!running.get() || clients.isEmpty()) return@addListener
                    val provider = future.get()
                    cameraProvider = provider

                    imageAnalysis?.let { existing ->
                        runCatching { provider.unbind(existing) }
                    }

                    val resolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(currentConfig.maxWidth, currentConfig.maxHeight),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()

                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .setResolutionSelector(resolutionSelector)
                        .build()

                    analysis.setAnalyzer(executor) { imageProxy ->
                        processFrame(imageProxy)
                    }

                    val preferredFacing = if (currentConfig.useFrontCamera) {
                        CameraSelector.LENS_FACING_FRONT
                    } else {
                        CameraSelector.LENS_FACING_BACK
                    }
                    val preferredSelector = CameraSelector.Builder()
                        .requireLensFacing(preferredFacing)
                        .build()
                    val fallbackFacing = if (preferredFacing == CameraSelector.LENS_FACING_FRONT) {
                        CameraSelector.LENS_FACING_BACK
                    } else {
                        CameraSelector.LENS_FACING_FRONT
                    }
                    val fallbackSelector = CameraSelector.Builder()
                        .requireLensFacing(fallbackFacing)
                        .build()
                    val selector = when {
                        provider.hasCamera(preferredSelector) -> preferredSelector
                        provider.hasCamera(fallbackSelector) -> {
                            config = config.copy(useFrontCamera = fallbackFacing == CameraSelector.LENS_FACING_FRONT)
                            fallbackSelector
                        }
                        else -> throw IllegalStateException("No camera hardware available on device")
                    }

                    provider.bindToLifecycle(owner, selector, analysis)
                    imageAnalysis = analysis
                    cameraBound.set(true)
                    updateIdleOrStreamingStatus()
                } catch (e: Exception) {
                    cameraBound.set(false)
                    Log.e(TAG, "Failed binding CameraX ImageAnalysis", e)
                    _status.value = BridgeItemStatus(
                        name = BRIDGE_NAME,
                        enabled = running.get(),
                        health = BridgeHealth.ERROR,
                        detail = "CameraX bind failed: ${e.message}",
                        endpoint = SOCKET_FILENAME
                    )
                }
            }, mainExecutor)
        }
    }

    private fun unbindCameraOnMain() {
        val mainExecutor = ContextCompat.getMainExecutor(context)
        mainExecutor.execute {
            val provider = cameraProvider
            val analysis = imageAnalysis
            if (provider != null && analysis != null) {
                runCatching { provider.unbind(analysis) }
            }
            imageAnalysis = null
            cameraBound.set(false)
            if (running.get()) {
                updateIdleOrStreamingStatus()
            }
        }
    }

    private fun processFrame(image: ImageProxy) {
        try {
            if (!running.get() || clients.isEmpty()) return

            val minFrameIntervalMs = 1000L / config.maxFps.coerceAtLeast(1)
            val now = SystemClock.elapsedRealtime()
            if ((now - lastFrameSentAtMs) < minFrameIntervalMs) return
            lastFrameSentAtMs = now

            if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return
            val evenWidth = image.width and 1.inv()
            val evenHeight = image.height and 1.inv()
            if (evenWidth <= 0 || evenHeight <= 0) return

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val nv21 = MjpegFrameFormatter.yuv420BuffersToNv21(
                width = evenWidth,
                height = evenHeight,
                yBuffer = yPlane.buffer,
                yRowStride = yPlane.rowStride,
                yPixelStride = yPlane.pixelStride,
                uBuffer = uPlane.buffer,
                uRowStride = uPlane.rowStride,
                uPixelStride = uPlane.pixelStride,
                vBuffer = vPlane.buffer,
                vRowStride = vPlane.rowStride,
                vPixelStride = vPlane.pixelStride
            )

            val baos = ByteArrayOutputStream(nv21.size / 4)
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, evenWidth, evenHeight, null)
            val compressed = yuvImage.compressToJpeg(
                Rect(0, 0, evenWidth, evenHeight),
                config.jpegQuality,
                baos
            )
            if (!compressed) return

            val chunk = MjpegFrameFormatter.formatFrame(baos.toByteArray())
            val deadClients = mutableListOf<ClientSession>()
            for (client in clients) {
                try {
                    client.writeFrame(chunk)
                } catch (_: IOException) {
                    deadClients += client
                }
            }
            deadClients.forEach { disconnectClient(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Frame encode error: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun updateIdleOrStreamingStatus() {
        val lensLabel = if (config.useFrontCamera) "front" else "back"
        val permissionOk = hasCameraPermission()
        val detail = when {
            !permissionOk -> "CAMERA permission required ($lensLabel ready)"
            clients.isNotEmpty() && cameraBound.get() ->
                "Streaming $lensLabel · ${config.maxWidth}x${config.maxHeight} · ${clients.size} client(s)"
            clients.isNotEmpty() -> "Client connected; binding $lensLabel camera..."
            else -> "Listening (camera idle · $lensLabel)"
        }
        val health = when {
            !permissionOk -> BridgeHealth.DEGRADED
            clients.isNotEmpty() && !cameraBound.get() -> BridgeHealth.STARTING
            else -> BridgeHealth.ACTIVE
        }
        _status.value = BridgeItemStatus(
            name = BRIDGE_NAME,
            enabled = running.get(),
            health = health,
            detail = detail,
            endpoint = SOCKET_FILENAME
        )
    }

    private class ClientSession(
        private val socket: LocalSocket,
        private val output: OutputStream
    ) {
        val closed = AtomicBoolean(false)

        @Synchronized
        @Throws(IOException::class)
        fun writeFrame(chunk: ByteArray) {
            if (closed.get()) throw IOException("Client closed")
            output.write(chunk)
            output.flush()
        }

        fun closeQuietly() {
            if (closed.compareAndSet(false, true)) {
                runCatching { output.close() }
                runCatching { socket.close() }
            }
        }
    }

    companion object {
        const val BRIDGE_NAME = "Camera Bridge (CameraX MJPEG)"
        const val SOCKET_FILENAME = "camera.sock"
        private const val TAG = "CameraMjpegBridge"
        private const val MAX_CLIENTS = 4
    }
}
