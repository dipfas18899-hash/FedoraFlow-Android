package org.fedoraflow.core.display

import org.fedoraflow.core.model.AudioBridgeConfig
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.model.RuntimeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GpuWatchdogAndConfigTest {

    private fun sampleManifest(
        gpuStack: GpuStack,
        preferredThreads: Int = 6,
        envVars: Map<String, String> = mapOf("container" to "proot-distro"),
        x11Args: List<String> = listOf(":0", "-ac", "-br")
    ): DriverManifest = DriverManifest(
        runtimeMode = RuntimeMode.PROOT,
        runtimeReason = "Unit test fixture",
        gpuStack = gpuStack,
        gpuReason = "Unit test GPU",
        preferredThreads = preferredThreads,
        envVars = envVars,
        x11Args = x11Args,
        audioConfig = AudioBridgeConfig(),
        vmMemoryMiB = 4096
    )

    @Test
    fun `turnip zink config sets exact Adreno env vars and discovers fallback ICD`() {
        val manifest = sampleManifest(GpuStack.TURNIP_ZINK)
        val existingIcd = "/usr/share/vulkan/icd.d/freedreno_icd.json"
        val config = GpuAcceleratorConfig.resolve(
            manifest = manifest,
            sharedTmpDir = "/data/user/0/org.fedoraflow.app/files/tmp",
            xkbConfigRoot = "/data/user/0/org.fedoraflow.app/files/xkb",
            fileExists = { it == existingIcd }
        )

        assertEquals(GpuStack.TURNIP_ZINK, config.effectiveStack)
        assertFalse(config.overrideApplied)
        assertEquals("zink", config.envVars["GALLIUM_DRIVER"])
        assertEquals("zink", config.envVars["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("noconform", config.envVars["TU_DEBUG"])
        assertEquals("mailbox", config.envVars["MESA_VK_WSI_PRESENT_MODE"])
        assertEquals("lazy", config.envVars["ZINK_DESCRIPTORS"])
        assertEquals(existingIcd, config.envVars["VK_ICD_FILENAMES"])
        assertEquals(existingIcd, config.envVars["VK_DRIVER_FILES"])
        assertEquals(existingIcd, config.vulkanIcdPath)
        assertNull(config.envVars["LIBGL_ALWAYS_SOFTWARE"])
        assertNull(config.envVars["VTEST_SOCKET_NAME"])
        assertEquals(":0", config.envVars["DISPLAY"])
        assertEquals("/data/user/0/org.fedoraflow.app/files/tmp", config.envVars["TMPDIR"])
        assertEquals("/data/user/0/org.fedoraflow.app/files/xkb", config.envVars["XKB_CONFIG_ROOT"])
        assertEquals("proot-distro", config.envVars["container"])
        assertEquals(listOf(":0", "-ac", "-br"), config.x11Args)
    }

    @Test
    fun `virgl angle config sets exact Mali env vars and Vulkan wrapper ICD`() {
        val manifest = sampleManifest(
            gpuStack = GpuStack.VIRGL_ANGLE,
            envVars = mapOf(
                "GALLIUM_DRIVER" to "zink",
                "TU_DEBUG" to "noconform",
                "LIBGL_ALWAYS_SOFTWARE" to "1"
            )
        )
        val angleIcd = "/usr/share/vulkan/icd.d/angle_icd.aarch64.json"
        val config = GpuAcceleratorConfig.resolve(
            manifest = manifest,
            fileExists = { it == angleIcd }
        )

        assertEquals(GpuStack.VIRGL_ANGLE, config.effectiveStack)
        assertEquals("virpipe", config.envVars["GALLIUM_DRIVER"])
        assertEquals("/tmp/.virgl_test", config.envVars["VTEST_SOCKET_NAME"])
        assertEquals("x11", config.envVars["EGL_PLATFORM"])
        assertEquals("vulkan", config.envVars["ANGLE_DEFAULT_PLATFORM"])
        assertEquals(angleIcd, config.envVars["VK_ICD_FILENAMES"])
        assertEquals(angleIcd, config.envVars["VK_DRIVER_FILES"])
        assertEquals("1", config.envVars["MESA_VK_IGNORE_CONFORMANCE_WARNING"])
        assertEquals("0", config.envVars["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("1", config.envVars["LIBGL_DRI3_DISABLE"])
        // Stale Turnip env vars must be stripped.
        assertNull(config.envVars["TU_DEBUG"])
        assertNull(config.envVars["ZINK_DESCRIPTORS"])
    }

    @Test
    fun `llvmpipe config sets software vars clamps threads and strips hardware vars`() {
        val manifest = sampleManifest(
            gpuStack = GpuStack.TURNIP_ZINK,
            preferredThreads = 64,
            envVars = mapOf(
                "GALLIUM_DRIVER" to "zink",
                "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
                "TU_DEBUG" to "noconform",
                "ZINK_DESCRIPTORS" to "lazy",
                "VTEST_SOCKET_NAME" to "/tmp/.virgl_test"
            )
        )
        val config = GpuAcceleratorConfig.resolve(
            manifest = manifest,
            gpuOverride = GpuStack.LLVMPIPE,
            fileExists = { false }
        )

        assertEquals(GpuStack.LLVMPIPE, config.effectiveStack)
        assertTrue(config.overrideApplied)
        assertEquals("1", config.envVars["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("llvmpipe", config.envVars["GALLIUM_DRIVER"])
        assertEquals("llvmpipe", config.envVars["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("1", config.envVars["LIBGL_DRI3_DISABLE"])
        assertEquals("16", config.envVars["LP_NUM_THREADS"])
        assertNull(config.envVars["TU_DEBUG"])
        assertNull(config.envVars["ZINK_DESCRIPTORS"])
        assertNull(config.envVars["VTEST_SOCKET_NAME"])
        assertTrue(config.x11Args.contains("-disable-dri3"))
    }

    @Test
    fun `x11 args include optional force-bgra legacy-drawing tag and deduplicate flags`() {
        val args = GpuAcceleratorConfig.buildX11Args(
            displayNumber = 1,
            forceBgra = true,
            legacyDrawing = true,
            disableDri3 = true,
            baseArgs = listOf(":0", "-ac", "-br", "-force-bgra", "-force-sysvshm", "-tag", "old"),
            documentTag = "fedora-main"
        )

        assertEquals(
            listOf(":1", "-ac", "-br", "-force-sysvshm", "-force-bgra", "-legacy-drawing", "-disable-dri3", "-tag", "fedora-main"),
            args
        )
    }

    @Test
    fun `watchdog succeeds on healthy hardware probe and stays ACTIVE`() {
        var now = 1_000L
        val watchdog = RendererWatchdog(
            initialRequestedStack = GpuStack.TURNIP_ZINK,
            clockMs = { now },
            probe = {
                now += 150L
                RendererProbeResult.Success("Turnip Adreno 750")
            }
        )

        val decision = watchdog.runProbe(GpuStack.TURNIP_ZINK)
        assertEquals(GpuStack.TURNIP_ZINK, decision.recommendedStack)
        assertFalse(decision.shouldFallback)
        assertEquals(BridgeHealth.ACTIVE, decision.health)
        assertEquals(0, watchdog.state.value.consecutiveFailures)
        assertEquals(150L, watchdog.state.value.lastInitDurationMs)
    }

    @Test
    fun `watchdog falls back immediately on hardware init failure or thrown exception`() {
        val store = InMemoryWatchdogStateStore()
        val watchdog = RendererWatchdog(
            initialRequestedStack = GpuStack.TURNIP_ZINK,
            stateStore = store,
            probe = { throw UnsatisfiedLinkError("libvulkan_freedreno.so missing") }
        )

        val decision = watchdog.runProbe(GpuStack.TURNIP_ZINK)
        assertEquals(GpuStack.LLVMPIPE, decision.recommendedStack)
        assertTrue(decision.shouldFallback)
        assertEquals(BridgeHealth.DEGRADED, decision.health)
        assertTrue(watchdog.state.value.fallbackActive)
        assertTrue(decision.diagnosticMessage.contains("UnsatisfiedLinkError"))
        assertTrue(store.load()?.fallbackActive == true)
    }

    @Test
    fun `watchdog falls back to llvmpipe after two consecutive crashes and persists until reset`() {
        val tmpDir = Files.createTempDirectory("ff-watchdog-test").toFile()
        try {
            val stateFile = File(tmpDir, "watchdog.properties")
            val store = FileWatchdogStateStore(stateFile)
            var now = 10_000L

            val watchdog1 = RendererWatchdog(
                initialRequestedStack = GpuStack.VIRGL_ANGLE,
                policy = WatchdogPolicy(maxConsecutiveFailures = 2, startupTimeoutMs = 5_000L),
                clockMs = { now },
                stateStore = store
            )

            watchdog1.beginInitialization(GpuStack.VIRGL_ANGLE)
            val crash1 = watchdog1.reportCrash("vtest segfault", exitCodeOrSignal = 139)
            assertEquals(GpuStack.VIRGL_ANGLE, crash1.recommendedStack)
            assertFalse(crash1.shouldFallback)
            assertEquals(1, watchdog1.state.value.consecutiveFailures)

            watchdog1.beginInitialization(GpuStack.VIRGL_ANGLE)
            val crash2 = watchdog1.reportCrash("vtest abort", exitCodeOrSignal = 134)
            assertEquals(GpuStack.LLVMPIPE, crash2.recommendedStack)
            assertTrue(crash2.shouldFallback)
            assertEquals(BridgeHealth.DEGRADED, crash2.health)
            assertEquals(2, watchdog1.state.value.consecutiveFailures)

            // New instance simulates app restart: persisted state keeps fallback active.
            val watchdog2 = RendererWatchdog(
                initialRequestedStack = GpuStack.VIRGL_ANGLE,
                policy = WatchdogPolicy(maxConsecutiveFailures = 2, startupTimeoutMs = 5_000L),
                clockMs = { now },
                stateStore = store
            )
            val nextStart = watchdog2.beginInitialization(GpuStack.VIRGL_ANGLE)
            assertEquals(GpuStack.LLVMPIPE, nextStart.recommendedStack)
            assertTrue(nextStart.shouldFallback)
            assertEquals(BridgeHealth.DEGRADED, nextStart.health)

            // Manual retry clears persisted failure state cleanly.
            val resetState = watchdog2.resetForManualRetry()
            assertEquals(GpuStack.VIRGL_ANGLE, resetState.activeStack)
            assertEquals(0, resetState.consecutiveFailures)
            assertFalse(resetState.fallbackActive)
            assertEquals(BridgeHealth.STOPPED, resetState.health)
            assertNull(store.load())

            val retryStart = watchdog2.beginInitialization(GpuStack.VIRGL_ANGLE)
            assertEquals(GpuStack.VIRGL_ANGLE, retryStart.recommendedStack)
            assertFalse(retryStart.shouldFallback)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `watchdog falls back to llvmpipe on startup timeout`() {
        var now = 5_000L
        val watchdog = RendererWatchdog(
            initialRequestedStack = GpuStack.TURNIP_ZINK,
            policy = WatchdogPolicy(maxConsecutiveFailures = 2, startupTimeoutMs = 3_000L),
            clockMs = { now }
        )

        watchdog.beginInitialization(GpuStack.TURNIP_ZINK)
        now += 2_999L
        assertFalse(watchdog.checkTimeout().shouldFallback)

        now += 1L
        val timeoutDecision = watchdog.checkTimeout()
        assertEquals(GpuStack.LLVMPIPE, timeoutDecision.recommendedStack)
        assertTrue(timeoutDecision.shouldFallback)
        assertEquals(BridgeHealth.DEGRADED, timeoutDecision.health)
        assertTrue(timeoutDecision.diagnosticMessage.contains("timed out"))
    }

    @Test
    fun `watchdog handles llvmpipe failure without throwing`() {
        val watchdog = RendererWatchdog(
            initialRequestedStack = GpuStack.LLVMPIPE,
            probe = { RendererProbeResult.Failure("no memory for framebuffer") }
        )

        val decision = watchdog.runProbe(GpuStack.LLVMPIPE)
        assertEquals(GpuStack.LLVMPIPE, decision.recommendedStack)
        assertFalse(decision.shouldFallback)
        assertEquals(BridgeHealth.ERROR, decision.health)
    }

    @Test
    fun `scaled dimensions match CVT alignment for 16_10 tablet and portrait phone`() {
        val tablet = X11DisplayBridge.computeScaledDimensions(2560, 1600, scalePercent = 125)
        assertEquals(2048 to 1280, tablet)

        val portrait = X11DisplayBridge.computeScaledDimensions(1080, 2400, scalePercent = 100)
        assertEquals(1080 to 2400, portrait)

        val exception1366 = X11DisplayBridge.computeScaledDimensions(1366, 768, scalePercent = 100)
        assertEquals(1366 to 768, exception1366)

        assertEquals("16:10", X11DisplayBridge.formatAspectRatio(2560, 1600))
        assertEquals(120f, X11DisplayBridge.selectBestSupportedRefreshRate(120f, listOf(60f, 90f, 120f)))
        assertEquals(90f, X11DisplayBridge.selectBestSupportedRefreshRate(100f, listOf(60f, 90f, 120f)))
    }

    @Test
    fun `cleanStaleLocksAndSockets removes only Display 0 lock and socket`() {
        val tmpDir = Files.createTempDirectory("ff-x11-locks").toFile()
        try {
            val unixDir = File(tmpDir, ".X11-unix").apply { mkdirs() }
            val lock0 = File(tmpDir, ".X0-lock").apply { writeText("1234\n") }
            val sock0 = File(unixDir, "X0").apply { writeText("") }
            val otherFile = File(unixDir, "X1").apply { writeText("") }
            val keepFile = File(tmpDir, "keep.txt").apply { writeText("ok") }

            val removed = X11DisplayBridge.cleanStaleLocksAndSocketsStatic(tmpDir, displayNumber = 0)
            assertTrue(removed.contains(".X0-lock"))
            assertTrue(removed.contains("X0"))
            assertFalse(lock0.exists())
            assertFalse(sock0.exists())
            assertTrue(otherFile.exists())
            assertTrue(keepFile.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `display bridge tracks X11ConnectionPhase transitions cleanly`() {
        val bridge = X11DisplayBridge()
        assertEquals(X11ConnectionPhase.STANDBY, bridge.state.value.connectionPhase)
        bridge.setConnectionPhase(X11ConnectionPhase.STARTING_X11, "Booting :0", socketReady = false)
        assertEquals(X11ConnectionPhase.STARTING_X11, bridge.state.value.connectionPhase)
        assertFalse(bridge.state.value.x11SocketReady)
        bridge.setConnectionPhase(X11ConnectionPhase.CONNECTING, "Socket ready", socketReady = true)
        assertEquals(X11ConnectionPhase.CONNECTING, bridge.state.value.connectionPhase)
        assertTrue(bridge.state.value.x11SocketReady)
    }
}
