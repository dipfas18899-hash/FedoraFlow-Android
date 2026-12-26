package org.fedoraflow.app

import android.Manifest
import android.content.pm.ServiceInfo
import android.os.Build
import org.fedoraflow.app.service.SessionServicePolicy
import org.fedoraflow.app.ui.BridgeKind
import org.fedoraflow.app.ui.FedoraUiLogic
import org.fedoraflow.core.model.CpuCluster
import org.fedoraflow.core.model.InstallStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStateMappingTest {

    @Test
    fun buildStageSteps_marksCompletedAndCurrentStages() {
        val steps = FedoraUiLogic.buildStageSteps(InstallStage.EXTRACTING)
        val profiling = steps.first { it.stage == InstallStage.PROFILING }
        val verifying = steps.first { it.stage == InstallStage.VERIFYING }
        val extracting = steps.first { it.stage == InstallStage.EXTRACTING }
        val desktop = steps.first { it.stage == InstallStage.BOOTSTRAPPING_DESKTOP }

        assertTrue(profiling.isCompleted)
        assertTrue(verifying.isCompleted)
        assertTrue(extracting.isCurrent)
        assertFalse(extracting.isCompleted)
        assertFalse(desktop.isCompleted)
        assertFalse(desktop.isCurrent)
    }

    @Test
    fun buildStageSteps_marksAllCompletedWhenRunning() {
        val steps = FedoraUiLogic.buildStageSteps(InstallStage.RUNNING)
        assertTrue(steps.all { it.isCompleted })
        assertTrue(steps.none { it.isCurrent || it.isFailed })
    }

    @Test
    fun buildStageSteps_handlesFailedStageSafely() {
        val steps = FedoraUiLogic.buildStageSteps(InstallStage.FAILED, errorDetail = "network timeout")
        assertTrue(steps.first().isFailed)
        assertFalse(steps.any { it.isCompleted })
    }

    @Test
    fun computeInstallButtonLabel_matchesLifecycle() {
        assertEquals(
            "Install & Launch Fedora",
            FedoraUiLogic.computeInstallButtonLabel(isInstalled = false, isRunning = false, stage = InstallStage.IDLE)
        )
        assertEquals(
            "Launch Fedora Desktop",
            FedoraUiLogic.computeInstallButtonLabel(isInstalled = true, isRunning = false, stage = InstallStage.IDLE)
        )
        assertEquals(
            "Setting Up Fedora…",
            FedoraUiLogic.computeInstallButtonLabel(isInstalled = false, isRunning = false, stage = InstallStage.DOWNLOADING)
        )
        assertEquals(
            "Open Workspace",
            FedoraUiLogic.computeInstallButtonLabel(isInstalled = true, isRunning = true, stage = InstallStage.RUNNING)
        )
    }

    @Test
    fun permissionsForBridge_respectsApiLevel() {
        assertEquals(
            emptyList<String>(),
            FedoraUiLogic.permissionsForBridge(BridgeKind.NOTIFICATIONS, sdkInt = Build.VERSION_CODES.S_V2)
        )
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            FedoraUiLogic.permissionsForBridge(BridgeKind.NOTIFICATIONS, sdkInt = Build.VERSION_CODES.TIRAMISU)
        )
        assertEquals(
            listOf(Manifest.permission.CAMERA),
            FedoraUiLogic.permissionsForBridge(BridgeKind.CAMERA, sdkInt = 36)
        )
        assertEquals(
            listOf(Manifest.permission.RECORD_AUDIO),
            FedoraUiLogic.permissionsForBridge(BridgeKind.AUDIO, sdkInt = 36)
        )
        assertTrue(FedoraUiLogic.permissionsForBridge(BridgeKind.GPU, sdkInt = 36).isEmpty())
        assertTrue(FedoraUiLogic.permissionsForBridge(BridgeKind.CLIPBOARD, sdkInt = 36).isEmpty())
    }

    @Test
    fun foregroundServiceType_guardsCameraAndMicByPermissionOnApi36() {
        val noPermsApi36 = SessionServicePolicy.computeForegroundServiceType(
            sdkInt = 36,
            hasCameraPermission = false,
            hasRecordAudioPermission = false
        )
        assertTrue((noPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) != 0)
        assertTrue((noPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) != 0)
        assertEquals(0, noPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        assertEquals(0, noPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        val bothPermsApi36 = SessionServicePolicy.computeForegroundServiceType(
            sdkInt = 36,
            hasCameraPermission = true,
            hasRecordAudioPermission = true
        )
        assertTrue((bothPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) != 0)
        assertTrue((bothPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0)
        assertTrue((bothPermsApi36 and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0)

        assertEquals(
            0,
            SessionServicePolicy.computeForegroundServiceType(
                sdkInt = Build.VERSION_CODES.P,
                hasCameraPermission = true,
                hasRecordAudioPermission = true
            )
        )
    }

    @Test
    fun formattingHelpers_clampAndFormatProperly() {
        assertEquals(50, FedoraUiLogic.sanitizeScalingPercent(10))
        assertEquals(200, FedoraUiLogic.sanitizeScalingPercent(280))
        assertEquals(125, FedoraUiLogic.sanitizeScalingPercent(125))
        assertEquals("0.0 GiB", FedoraUiLogic.formatBytesGiB(0L))
        assertEquals("8.0 GiB", FedoraUiLogic.formatBytesGiB(8L * 1024L * 1024L * 1024L))

        val summary = FedoraUiLogic.computeClusterSummary(
            clusters = listOf(
                CpuCluster(coreIndices = listOf(0, 1, 2, 3), role = "LITTLE", minMhz = 600, maxMhz = 2000),
                CpuCluster(coreIndices = listOf(4, 5, 6, 7), role = "BIG", minMhz = 800, maxMhz = 3200)
            ),
            cpuCount = 8
        )
        assertTrue(summary.contains("8 cores"))
        assertTrue(summary.contains("4× LITTLE (2.00 GHz)"))
        assertTrue(summary.contains("4× BIG (3.20 GHz)"))
    }
}
