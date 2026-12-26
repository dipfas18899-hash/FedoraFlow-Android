package org.fedoraflow.core.bridges

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BridgeProtocolAndResilienceTest {

    // --- Notification Protocol ---

    @Test
    fun notificationFrameRoundTripsValidPayload() {
        val original = GuestNotificationPayload(
            appName = "GNOME Terminal",
            title = "Build succeeded",
            body = "Fedora 44 ARM64 image ready — ✓",
            urgency = 2,
            iconBase64 = "iVBORw0KGgo=",
            replacesId = 42,
            expireTimeoutMs = 5000
        )
        val encoded = NotificationProtocol.encodeFrame(original)
        val decoded = NotificationProtocol.decodeFrame(ByteArrayInputStream(encoded))
        assertEquals(original, decoded)
    }

    @Test
    fun notificationReadReturnsNullOnCleanEof() {
        assertNull(NotificationProtocol.decodeFrame(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun notificationRejectsZeroNegativeAndOversizedLengths() {
        val invalidLengths = listOf(0, -1, -100, NotificationProtocol.MAX_PAYLOAD_BYTES + 1, Int.MAX_VALUE)
        for (len in invalidLengths) {
            val header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(len).array()
            try {
                NotificationProtocol.readFrame(ByteArrayInputStream(header))
                fail("Expected ProtocolException for length $len")
            } catch (_: ProtocolException) {
                // expected
            }
        }
    }

    @Test
    fun notificationEncodeRejectsOversizedPayload() {
        val oversized = ByteArray(NotificationProtocol.MAX_PAYLOAD_BYTES + 1) { 'a'.code.toByte() }
        try {
            NotificationProtocol.encodeRawJsonFrame(oversized)
            fail("Expected IllegalArgumentException for oversized payload")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun notificationRejectsTruncatedBody() {
        val frame = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            .putInt(16)
            .put(byteArrayOf(1, 2, 3, 4))
            .array()
        try {
            NotificationProtocol.readFrame(ByteArrayInputStream(frame))
            fail("Expected EOFException on truncated body")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun notificationRejectsMalformedUtf8AndInvalidJson() {
        val badUtf8 = byteArrayOf(0xC3.toByte(), 0x28.toByte())
        try {
            NotificationProtocol.decodePayload(badUtf8)
            fail("Expected ProtocolException for malformed UTF-8")
        } catch (_: ProtocolException) {
            // expected
        }

        val invalidJson = "{not valid json".toByteArray(Charsets.UTF_8)
        try {
            NotificationProtocol.decodePayload(invalidJson)
            fail("Expected exception for invalid JSON")
        } catch (_: Exception) {
            // expected SerializationException
        }
    }

    // --- MJPEG Frame Formatter ---

    @Test
    fun mjpegHttpHeaderIncludesMultipartBoundary() {
        val header = String(MjpegFrameFormatter.httpHeader(), Charsets.US_ASCII)
        assertTrue(header.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(header.contains("Content-Type: multipart/x-mixed-replace; boundary=fedoraflow\r\n"))
        assertTrue(header.endsWith("\r\n\r\n"))
    }

    @Test
    fun mjpegFrameWrapsBoundaryContentLengthAndBinaryBytes() {
        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03, 0xFF.toByte(), 0xD9.toByte()
        )
        val chunk = MjpegFrameFormatter.formatFrame(fakeJpeg)
        val expectedHeader = (
            "--fedoraflow\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${fakeJpeg.size}\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val expectedTrailer = "\r\n".toByteArray(Charsets.US_ASCII)

        val expected = ByteArray(expectedHeader.size + fakeJpeg.size + expectedTrailer.size)
        System.arraycopy(expectedHeader, 0, expected, 0, expectedHeader.size)
        System.arraycopy(fakeJpeg, 0, expected, expectedHeader.size, fakeJpeg.size)
        System.arraycopy(
            expectedTrailer,
            0,
            expected,
            expectedHeader.size + fakeJpeg.size,
            expectedTrailer.size
        )

        assertArrayEquals(expected, chunk)
    }

    @Test
    fun yuv420ToNv21HandlesPaddedSemiPlanarStrides() {
        // 4x2 image: Y row stride 6 (2 padding bytes), U/V pixel stride 2 (interleaved semi-planar)
        val y = byteArrayOf(
            1, 2, 3, 4, 99, 99,
            5, 6, 7, 8, 99, 99
        )
        // Row of 2 chroma samples with stride 2 -> indices 0, 2 (last trailing byte may be omitted)
        val v = byteArrayOf(50, 0, 60)
        val u = byteArrayOf(70, 0, 80)

        val nv21 = MjpegFrameFormatter.yuv420ToNv21(
            width = 4,
            height = 2,
            yBytes = y,
            yRowStride = 6,
            yPixelStride = 1,
            uBytes = u,
            uRowStride = 4,
            uPixelStride = 2,
            vBytes = v,
            vRowStride = 4,
            vPixelStride = 2
        )

        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 50, 70, 60, 80),
            nv21
        )
    }

    // --- PulseAudio Config Generator ---

    @Test
    fun pulseConfigGeneratesAAudioDefaultPaWithAllRequiredModules() {
        val pa = PulseConfigGenerator.generateDefaultPa(
            PulsePaConfig(
                port = 4713,
                unixSocketPath = "/data/user/0/org.fedoraflow.app/files/tmp/pulse.sock",
                sinkBackend = AudioSinkBackend.AAUDIO,
                enableMicSource = true,
                sampleRateHz = 48000
            )
        )
        assertTrue(pa.contains("load-module module-native-protocol-tcp auth-ip-acl=127.0.0.1 auth-anonymous=1 port=4713"))
        assertTrue(pa.contains("load-module module-native-protocol-unix auth-anonymous=1 socket=/data/user/0/org.fedoraflow.app/files/tmp/pulse.sock"))
        assertTrue(pa.contains("load-module module-aaudio-sink rate=48000"))
        assertFalse(pa.contains("module-sles-sink"))
        assertTrue(pa.contains("load-module module-sles-source rate=48000"))
        assertTrue(pa.contains("load-module module-always-sink"))
        assertTrue(pa.contains("load-module module-rescue-streams"))
        assertTrue(pa.contains("load-module module-suspend-on-idle"))
    }

    @Test
    fun pulseConfigSwitchesToOpenSlEsAndRespectsMicToggle() {
        val pa = PulseConfigGenerator.generateDefaultPa(
            PulsePaConfig(
                port = 4714,
                sinkBackend = AudioSinkBackend.OPENSL_ES,
                enableMicSource = false,
                sampleRateHz = 44100
            )
        )
        assertTrue(pa.contains("port=4714"))
        assertTrue(pa.contains("load-module module-sles-sink rate=44100"))
        assertFalse(pa.contains("module-aaudio-sink"))
        assertFalse(pa.contains("module-sles-source"))
        assertFalse(pa.contains("module-native-protocol-unix"))
    }

    @Test
    fun parseSonameMapAcceptsValidEntriesAndRejectsTraversal() {
        val parsed = PulseConfigGenerator.parseSonameMap(
            """{"libexpat.so.1":"libexpat.so","libtalloc.so.2":"libtalloc.so"}"""
        )
        assertEquals("libexpat.so", parsed["libexpat.so.1"])
        assertEquals("libtalloc.so", parsed["libtalloc.so.2"])

        try {
            PulseConfigGenerator.parseSonameMap("""{"../evil.so":"libexpat.so"}""")
            fail("Expected IllegalArgumentException for path traversal in soname_map")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun aaudioFailureDetectionMatchesExpectedStderr() {
        assertTrue(PulseConfigGenerator.looksLikeAAudioFailure(listOf("E: Failed to load module \"module-aaudio-sink\"")))
        assertFalse(PulseConfigGenerator.looksLikeAAudioFailure(listOf("I: Server running normally")))
    }

    // --- Exponential Backoff ---

    @Test
    fun exponentialBackoffScalesClampsPreventsOverflowAndResets() {
        val backoff = ExponentialBackoff(initialDelayMs = 500L, maxDelayMs = 4_000L, factor = 2.0)
        assertEquals(500L, backoff.delayForAttempt(0))
        assertEquals(1_000L, backoff.delayForAttempt(1))
        assertEquals(2_000L, backoff.delayForAttempt(2))
        assertEquals(4_000L, backoff.delayForAttempt(3))
        assertEquals(4_000L, backoff.delayForAttempt(50))
        assertEquals(4_000L, backoff.delayForAttempt(10_000))
        assertEquals(500L, backoff.delayForAttempt(-3))

        assertEquals(500L, backoff.nextDelayMs())
        assertEquals(1_000L, backoff.nextDelayMs())
        assertEquals(2, backoff.attempts)

        backoff.reset()
        assertEquals(0, backoff.attempts)
        assertEquals(500L, backoff.nextDelayMs())
    }

    // --- Clipboard Hash Deduplication ---

    @Test
    fun clipboardDeduplicatorPreventsEchoesAndRateLimitsRapidChanges() {
        val dedup = ClipboardDeduplicator(minIntervalMs = 150L)

        // First value accepted
        assertTrue(dedup.shouldAccept("hello fedora", nowMs = 1000L))
        // Distinct text within minIntervalMs rejected (rate limit)
        assertFalse(dedup.shouldAccept("too fast", nowMs = 1050L))
        // Identical text rejected even long after minIntervalMs (echo prevention)
        assertFalse(dedup.shouldAccept("hello fedora", nowMs = 5000L))
        // Distinct text after minIntervalMs accepted
        assertTrue(dedup.shouldAccept("second copy", nowMs = 5200L))
        // Recorded hash suppresses immediate Android listener echo
        val hash = dedup.recordHash("from guest", nowMs = 6000L)
        assertEquals(ClipboardDeduplicator.sha256Hex("from guest"), hash)
        assertFalse(dedup.shouldAccept("from guest", nowMs = 7000L))
        assertNotEquals(
            ClipboardDeduplicator.sha256Hex("from guest"),
            ClipboardDeduplicator.sha256Hex("different")
        )
    }

    // --- Auto Gboard IME Socket Protocol ---

    @Test
    fun imeSocketBridgeParsesShowHideAndIgnoresUnknown() {
        assertEquals(true, ImeSocketBridge.parseImeCommand("SHOW"))
        assertEquals(true, ImeSocketBridge.parseImeCommand("  show \n"))
        assertEquals(false, ImeSocketBridge.parseImeCommand("HIDE"))
        assertEquals(false, ImeSocketBridge.parseImeCommand("hide\r\n"))
        assertNull(ImeSocketBridge.parseImeCommand(""))
        assertNull(ImeSocketBridge.parseImeCommand("TOGGLE"))
    }
}
