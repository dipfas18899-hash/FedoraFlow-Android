package org.fedoraflow.core.runtime

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * Streaming SHA-256 computation with constant-time digest comparison.
 */
object Sha256Verifier {
    private const val DEFAULT_BUFFER_SIZE = 64 * 1024
    private const val HEX_CHARS = "0123456789abcdef"

    data class VerificationResult(
        val valid: Boolean,
        val actualHex: String,
        val expectedHex: String
    )

    fun computeSha256Hex(
        file: File,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
        onBytesRead: ((Long) -> Unit)? = null
    ): String {
        FileInputStream(file).use { input ->
            return computeSha256Hex(input, bufferSize, onBytesRead)
        }
    }

    fun computeSha256Hex(
        input: InputStream,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
        onBytesRead: ((Long) -> Unit)? = null
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
            total += read
            onBytesRead?.invoke(total)
        }
        return digest.digest().toLowerHex()
    }

    fun verify(
        file: File,
        expectedHex: String,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
        onBytesRead: ((Long) -> Unit)? = null
    ): VerificationResult {
        val normalizedExpected = expectedHex.trim().lowercase()
        val actual = computeSha256Hex(file, bufferSize, onBytesRead)
        val valid = constantTimeEqualsHex(actual, normalizedExpected)
        return VerificationResult(
            valid = valid,
            actualHex = actual,
            expectedHex = normalizedExpected
        )
    }

    fun isValidSha256Hex(hex: String): Boolean {
        val trimmed = hex.trim()
        if (trimmed.length != 64) return false
        for (ch in trimmed) {
            val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
            if (!isHex) return false
        }
        return true
    }

    /**
     * Compares two SHA-256 hex strings in constant time by decoding both to 32-byte digests
     * and delegating to [MessageDigest.isEqual].
     */
    fun constantTimeEqualsHex(actualHex: String, expectedHex: String): Boolean {
        val actualBytes = decodeHexOrNull(actualHex.trim())
        val expectedBytes = decodeHexOrNull(expectedHex.trim())
        if (actualBytes == null || expectedBytes == null) {
            return false
        }
        return MessageDigest.isEqual(actualBytes, expectedBytes)
    }

    private fun decodeHexOrNull(hex: String): ByteArray? {
        if (hex.length != 64) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = hexDigitValue(hex[i * 2])
            val lo = hexDigitValue(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigitValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
