package org.fedoraflow.app

import kotlinx.serialization.json.Json
import org.fedoraflow.app.appfunctions.FedoraFlowAppFunctions
import org.fedoraflow.app.controller.FedoraFlowActionController
import org.fedoraflow.app.firebase.DiagnosticReport
import org.fedoraflow.app.firebase.RemoteRuntimeConfig
import org.fedoraflow.core.model.GpuStack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionControllerAndAiTest {

    @Test
    fun remoteConfig_parseProotFlagsFiltersEmptyAndTraversal() {
        val flags = RemoteRuntimeConfig.parseProotFlags(" --link2symlink   -k 5.15  ../escape  --kill-on-exit ")
        assertEquals(listOf("--link2symlink", "-k", "5.15", "--kill-on-exit"), flags)
    }

    @Test
    fun remoteConfig_parseEnvJsonStripsLdLibraryPathAndHandlesInvalidJson() {
        val parsed = RemoteRuntimeConfig.parseEnvJson(
            """{"GALLIUM_DRIVER":"virpipe","LD_LIBRARY_PATH":"/evil","LIBGL_DRI3_DISABLE":"1"}"""
        )
        assertEquals("virpipe", parsed["GALLIUM_DRIVER"])
        assertEquals("1", parsed["LIBGL_DRI3_DISABLE"])
        assertFalse(parsed.containsKey("LD_LIBRARY_PATH"))

        assertTrue(RemoteRuntimeConfig.parseEnvJson("not-json").isEmpty())
    }

    @Test
    fun actionController_parsesRendererModesAndBlocksDestructiveCommands() {
        assertEquals(GpuStack.LLVMPIPE, FedoraFlowActionController.parseRendererMode("llvmpipe"))
        assertEquals(GpuStack.LLVMPIPE, FedoraFlowActionController.parseRendererMode("SOFTWARE"))
        assertEquals(GpuStack.VIRGL_ANGLE, FedoraFlowActionController.parseRendererMode("virgl_vulkan"))
        assertEquals(GpuStack.TURNIP_ZINK, FedoraFlowActionController.parseRendererMode("turnip_zink"))
        assertNull(FedoraFlowActionController.parseRendererMode("unknown"))

        assertTrue(FedoraFlowActionController.isBlockedDestructiveCommand("rm -rf /"))
        assertTrue(FedoraFlowActionController.isBlockedDestructiveCommand("mkfs.ext4 /dev/sda1"))
        assertTrue(FedoraFlowActionController.isBlockedDestructiveCommand("dd if=/dev/zero of=/dev/block/sda"))
        assertTrue(FedoraFlowActionController.isBlockedDestructiveCommand(":(){ :|:& };:"))

        assertFalse(FedoraFlowActionController.isBlockedDestructiveCommand("which startxfce4"))
        assertFalse(FedoraFlowActionController.isBlockedDestructiveCommand("ls -la /tmp/.X11-unix"))
        assertFalse(FedoraFlowActionController.isBlockedDestructiveCommand("dnf5 list installed xfwm4"))
    }

    @Test
    fun diagnosticReport_serializesAndDeserializesRoundTrip() {
        val json = Json { encodeDefaults = true }
        val original = DiagnosticReport(
            timestampIso = "2026-12-26T18:00:00Z",
            timestampEpochMs = 1_798_308_000_000L,
            appVersion = "1.2.0",
            versionCode = 10200,
            failureCategory = "x11_exit_127",
            summary = "libXlorie.so missing",
            autoHealAttempts = 3,
            deviceHardware = mapOf("gpuVendor" to "MALI", "soc" to "MT8781"),
            activeRenderer = "LLVMPIPE",
            scriptHashesText = "install_xfce4.sh=abcdef0123456789",
            x11SocketStatus = "missing:/files/usr/tmp/.X11-unix/X0",
            x11Phase = "ERROR",
            stackTrace = "",
            logsText = "line1\nline2"
        )
        val encoded = json.encodeToString(DiagnosticReport.serializer(), original)
        val decoded = json.decodeFromString(DiagnosticReport.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun appFunctions_exposesExpectedFiveHeadlessActions() {
        assertEquals(
            listOf("launchDesktop", "shutdownDesktop", "restartX11", "retryGpu", "getStatus"),
            FedoraFlowAppFunctions.EXPOSED_ACTIONS
        )
    }
}
