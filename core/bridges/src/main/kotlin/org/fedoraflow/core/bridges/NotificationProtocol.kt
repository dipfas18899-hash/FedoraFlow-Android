package org.fedoraflow.core.bridges

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.Base64

@Serializable
data class GuestNotificationPayload(
    val appName: String = "Fedora",
    val title: String,
    val body: String = "",
    val urgency: Int = 1,
    val iconBase64: String? = null,
    val replacesId: Int? = null,
    val expireTimeoutMs: Int? = null
)

/**
 * Length-prefixed UTF-8 JSON framing (4-byte big-endian header, strict 2 MiB payload cap)
 * shared by the Fedora guest notification and clipboard bridges.
 */
object NotificationProtocol {
    const val MAX_PAYLOAD_BYTES: Int = 2 * 1024 * 1024
    const val HEADER_BYTES: Int = 4

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = true
    }

    fun encodeFrame(payload: GuestNotificationPayload): ByteArray {
        val raw = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        return encodeRawJsonFrame(raw)
    }

    fun encodeRawJsonFrame(jsonBytes: ByteArray): ByteArray {
        if (jsonBytes.isEmpty()) {
            throw IllegalArgumentException("Payload must not be empty")
        }
        if (jsonBytes.size > MAX_PAYLOAD_BYTES) {
            throw IllegalArgumentException(
                "Payload size ${jsonBytes.size} exceeds max cap $MAX_PAYLOAD_BYTES bytes"
            )
        }
        val frame = ByteArray(HEADER_BYTES + jsonBytes.size)
        val header = ByteBuffer.wrap(frame, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        header.putInt(jsonBytes.size)
        System.arraycopy(jsonBytes, 0, frame, HEADER_BYTES, jsonBytes.size)
        return frame
    }

    /**
     * Reads one length-prefixed frame from [input].
     * Returns `null` only on clean EOF before the 4-byte header starts.
     * Throws [ProtocolException] on invalid/oversized lengths and [EOFException] on truncation.
     */
    @Throws(IOException::class)
    fun readFrame(input: InputStream, maxPayloadBytes: Int = MAX_PAYLOAD_BYTES): ByteArray? {
        require(maxPayloadBytes in 1..MAX_PAYLOAD_BYTES) {
            "maxPayloadBytes must be in 1..$MAX_PAYLOAD_BYTES"
        }
        val header = ByteArray(HEADER_BYTES)
        val firstByte = input.read()
        if (firstByte == -1) {
            return null
        }
        header[0] = firstByte.toByte()
        readFully(input, header, 1, HEADER_BYTES - 1)

        val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int
        if (length <= 0 || length > maxPayloadBytes) {
            throw ProtocolException(
                "Invalid frame length $length (allowed: 1..$maxPayloadBytes bytes)"
            )
        }

        val payload = ByteArray(length)
        readFully(input, payload, 0, length)
        return payload
    }

    fun decodePayload(jsonBytes: ByteArray): GuestNotificationPayload {
        if (jsonBytes.isEmpty() || jsonBytes.size > MAX_PAYLOAD_BYTES) {
            throw ProtocolException(
                "Invalid JSON payload size ${jsonBytes.size} (allowed: 1..$MAX_PAYLOAD_BYTES bytes)"
            )
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(jsonBytes)).toString()
        } catch (e: Exception) {
            throw ProtocolException("Malformed UTF-8 payload: ${e.message}")
        }
        return json.decodeFromString(GuestNotificationPayload.serializer(), text)
    }

    @Throws(IOException::class)
    fun decodeFrame(input: InputStream): GuestNotificationPayload? {
        val frame = readFrame(input) ?: return null
        return decodePayload(frame)
    }

    /**
     * Safely decodes an optional Base64 icon payload with a strict decoded size limit.
     */
    fun decodeIconBytes(iconBase64: String?, maxDecodedBytes: Int = 1024 * 1024): ByteArray? {
        if (iconBase64.isNullOrBlank()) return null
        val cleaned = iconBase64.trim()
        // Quick upper-bound check before allocating decoded array
        val estimatedMax = (cleaned.length.toLong() * 3L) / 4L
        if (estimatedMax > maxDecodedBytes + 4L) {
            return null
        }
        return try {
            val bytes = Base64.getMimeDecoder().decode(cleaned)
            if (bytes.size in 1..maxDecodedBytes) bytes else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    @Throws(IOException::class)
    private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(dest, offset + readTotal, length - readTotal)
            if (n < 0) {
                throw EOFException("Unexpected EOF after $readTotal of $length bytes")
            }
            readTotal += n
        }
    }
}
