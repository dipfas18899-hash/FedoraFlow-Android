package org.fedoraflow.core.bridges

import java.security.MessageDigest
import kotlin.math.min
import kotlin.math.pow

/**
 * Computes bounded exponential backoff delays for bridge daemon restarts and socket reconnects.
 */
class ExponentialBackoff(
    val initialDelayMs: Long = 500L,
    val maxDelayMs: Long = 15_000L,
    val factor: Double = 2.0
) {
    init {
        require(initialDelayMs > 0L) { "initialDelayMs must be positive" }
        require(maxDelayMs >= initialDelayMs) { "maxDelayMs must be >= initialDelayMs" }
        require(factor >= 1.0 && factor.isFinite()) { "factor must be finite and >= 1.0" }
    }

    private var currentAttempt: Int = 0

    val attempts: Int
        get() = currentAttempt

    /**
     * Pure calculation returning the backoff delay for a 0-based retry [attempt],
     * safely clamped to [maxDelayMs] without integer overflow.
     */
    fun delayForAttempt(attempt: Int): Long {
        if (attempt <= 0) return initialDelayMs
        val scaled = initialDelayMs.toDouble() * factor.pow(attempt.toDouble())
        return if (!scaled.isFinite() || scaled >= maxDelayMs.toDouble()) {
            maxDelayMs
        } else {
            min(maxDelayMs, scaled.toLong().coerceAtLeast(initialDelayMs))
        }
    }

    fun nextDelayMs(): Long {
        val delay = delayForAttempt(currentAttempt)
        if (currentAttempt < Int.MAX_VALUE) {
            currentAttempt++
        }
        return delay
    }

    fun reset() {
        currentAttempt = 0
    }
}

/**
 * Hash-based deduplicator and rate limiter preventing bidirectional clipboard echo loops.
 */
class ClipboardDeduplicator(
    private val minIntervalMs: Long = 150L
) {
    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be non-negative" }
    }

    @Volatile
    private var lastHash: String? = null

    @Volatile
    private var lastAcceptedAtMs: Long = Long.MIN_VALUE

    /**
     * Returns true if [text] has a different SHA-256 hash than the last seen value and
     * respects [minIntervalMs]. Updates internal state when accepted.
     */
    @Synchronized
    fun shouldAccept(text: String, nowMs: Long): Boolean {
        val hash = sha256Hex(text)
        if (hash == lastHash) {
            return false
        }
        if (lastAcceptedAtMs != Long.MIN_VALUE && (nowMs - lastAcceptedAtMs) < minIntervalMs) {
            return false
        }
        lastHash = hash
        lastAcceptedAtMs = nowMs
        return true
    }

    /**
     * Records a hash originated internally (e.g., when applying a guest update to Android's
     * clipboard) so the resulting change listener callback is suppressed as an echo.
     */
    @Synchronized
    fun recordHash(text: String, nowMs: Long): String {
        val hash = sha256Hex(text)
        lastHash = hash
        lastAcceptedAtMs = nowMs
        return hash
    }

    @Synchronized
    fun currentHash(): String? = lastHash

    @Synchronized
    fun reset() {
        lastHash = null
        lastAcceptedAtMs = Long.MIN_VALUE
    }

    companion object {
        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            val out = CharArray(digest.size * 2)
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                out[i * 2] = hex[v ushr 4]
                out[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(out)
        }
    }
}
