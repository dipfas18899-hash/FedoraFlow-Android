package org.fedoraflow.core.bridges

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Formats JPEG frames into HTTP multipart/x-mixed-replace MJPEG chunks and safely converts
 * YUV_420_888 camera planes into tightly packed NV21 bytes for JPEG compression.
 */
object MjpegFrameFormatter {
    const val BOUNDARY = "fedoraflow"
    private const val CRLF = "\r\n"

    private val HTTP_HEADER_BYTES: ByteArray = buildString {
        append("HTTP/1.1 200 OK").append(CRLF)
        append("Content-Type: multipart/x-mixed-replace; boundary=").append(BOUNDARY).append(CRLF)
        append("Cache-Control: no-cache, no-store, must-revalidate").append(CRLF)
        append("Pragma: no-cache").append(CRLF)
        append("Connection: close").append(CRLF)
        append(CRLF)
    }.toByteArray(Charsets.US_ASCII)

    private val TRAILER_BYTES: ByteArray = CRLF.toByteArray(Charsets.US_ASCII)

    fun httpHeader(): ByteArray = HTTP_HEADER_BYTES.copyOf()

    fun formatFrame(jpegBytes: ByteArray): ByteArray {
        val header = buildString {
            append("--").append(BOUNDARY).append(CRLF)
            append("Content-Type: image/jpeg").append(CRLF)
            append("Content-Length: ").append(jpegBytes.size).append(CRLF)
            append(CRLF)
        }.toByteArray(Charsets.US_ASCII)

        val out = ByteArrayOutputStream(header.size + jpegBytes.size + TRAILER_BYTES.size)
        out.write(header)
        out.write(jpegBytes)
        out.write(TRAILER_BYTES)
        return out.toByteArray()
    }

    /**
     * Converts planar or semi-planar YUV_420_888 byte arrays into NV21 (`YYYY... VUVU...`).
     */
    fun yuv420ToNv21(
        width: Int,
        height: Int,
        yBytes: ByteArray,
        yRowStride: Int,
        yPixelStride: Int = 1,
        uBytes: ByteArray,
        uRowStride: Int,
        uPixelStride: Int,
        vBytes: ByteArray,
        vRowStride: Int,
        vPixelStride: Int
    ): ByteArray {
        require(width > 0 && height > 0) { "Frame dimensions must be positive" }
        require(width % 2 == 0 && height % 2 == 0) { "Frame dimensions must be even for NV21" }

        val nv21 = ByteArray(width * height + (width * height) / 2)
        var pos = 0

        for (row in 0 until height) {
            val rowOffset = row * yRowStride
            if (yPixelStride == 1 && rowOffset + width <= yBytes.size) {
                System.arraycopy(yBytes, rowOffset, nv21, pos, width)
                pos += width
            } else {
                for (col in 0 until width) {
                    val idx = rowOffset + col * yPixelStride
                    nv21[pos++] = if (idx < yBytes.size) yBytes[idx] else 0
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        for (row in 0 until chromaHeight) {
            val vRowOffset = row * vRowStride
            val uRowOffset = row * uRowStride
            for (col in 0 until chromaWidth) {
                val vIdx = vRowOffset + col * vPixelStride
                val uIdx = uRowOffset + col * uPixelStride
                nv21[pos++] = if (vIdx < vBytes.size) vBytes[vIdx] else 128.toByte()
                nv21[pos++] = if (uIdx < uBytes.size) uBytes[uIdx] else 128.toByte()
            }
        }
        return nv21
    }

    /**
     * Converts CameraX [ByteBuffer] planes directly to NV21 without modifying buffer positions.
     */
    fun yuv420BuffersToNv21(
        width: Int,
        height: Int,
        yBuffer: ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int
    ): ByteArray {
        val yDup = yBuffer.duplicate().apply { rewind() }
        val uDup = uBuffer.duplicate().apply { rewind() }
        val vDup = vBuffer.duplicate().apply { rewind() }

        val yBytes = ByteArray(yDup.remaining()).also { yDup.get(it) }
        val uBytes = ByteArray(uDup.remaining()).also { uDup.get(it) }
        val vBytes = ByteArray(vDup.remaining()).also { vDup.get(it) }

        return yuv420ToNv21(
            width = width,
            height = height,
            yBytes = yBytes,
            yRowStride = yRowStride,
            yPixelStride = yPixelStride,
            uBytes = uBytes,
            uRowStride = uRowStride,
            uPixelStride = uPixelStride,
            vBytes = vBytes,
            vRowStride = vRowStride,
            vPixelStride = vPixelStride
        )
    }
}
