package org.fedoraflow.app.controller

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.fedoraflow.app.AppContainer
import org.fedoraflow.app.service.FedoraSessionService
import org.fedoraflow.app.service.X11HostService
import org.fedoraflow.core.display.X11ConnectionPhase
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.DesktopEnvironment
import org.fedoraflow.core.model.GpuStack
import org.fedoraflow.core.profiler.DriverProfileSelector
import org.fedoraflow.core.runtime.ScriptUpdateResult

@Serializable
data class WorkspaceStatusSnapshot(
    val x11ServiceRunning: Boolean,
    val x11ServerProcessRunning: Boolean,
    val x11Phase: String,
    val x11SocketPath: String,
    val x11SocketExists: Boolean,
    val x11LastExitCode: Int?,
    val activeProotPid: Long?,
    val activeX11Pid: Long?,
    val prootRunning: Boolean,
    val ramAvailableMiB: Long,
    val ramTotalMiB: Long,
    val lowMemory: Boolean,
    val activeDesktopPreset: String,
    val activeRendererMode: String,
    val fallbackActive: Boolean,
    val rootfsInstalled: Boolean,
    val xfce4Installed: Boolean,
    val lxqtInstalled: Boolean,
    val editableScripts: List<String>
)

@Serializable
data class ActionResult(
    val ok: Boolean,
    val message: String,
    val detail: String = ""
)

@Serializable
data class CommandExecutionResult(
    val exitCode: Int,
    val outputLines: List<String>
)

/**
 * Single centralized action layer backing:
 * 1. Jetpack Compose UI (`FedoraFlowViewModel`)
 * 2. Embedded Firebase AI Logic function-calling tools (`FedoraFlowAiSupervisor`)
 * 3. Android 16+ `AppFunctions` headless background hooks (`FedoraFlowAppFunctions`)
 */
class FedoraFlowActionController(
    private val context: Context,
    private val container: AppContainer
) {
    @Volatile
    var selectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE4

    @Volatile
    var rendererOverride: GpuStack? = null

    fun getStageConsoleLogs(tailLines: Int = 100): List<String> =
        container.runtimeManager.getTailLogs(tailLines)

    fun getStatus(): WorkspaceStatusSnapshot {
        val am = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val display = container.displayBridge.state.value
        val socketFile = container.paths.x11SocketFile(0)
        val install = container.runtimeManager.getInstallStatus()
        val watchdog = container.watchdog.state.value
        val activeStack = rendererOverride ?: watchdog.activeStack

        return WorkspaceStatusSnapshot(
            x11ServiceRunning = X11HostService.isServiceRunning.value,
            x11ServerProcessRunning = display.serverRunning,
            x11Phase = display.connectionPhase.name,
            x11SocketPath = socketFile.absolutePath,
            x11SocketExists = socketFile.exists(),
            x11LastExitCode = display.lastExitCode,
            activeProotPid = container.runtimeManager.activeProotPid(),
            activeX11Pid = container.displayBridge.activeServerPid(),
            prootRunning = container.runtimeManager.isRunning(),
            ramAvailableMiB = memInfo.availMem / (1024L * 1024L),
            ramTotalMiB = memInfo.totalMem / (1024L * 1024L),
            lowMemory = memInfo.lowMemory,
            activeDesktopPreset = selectedDesktop.id,
            activeRendererMode = activeStack.name,
            fallbackActive = watchdog.fallbackActive,
            rootfsInstalled = install.rootfsInstalled,
            xfce4Installed = install.xfceInstalled,
            lxqtInstalled = install.lxqtInstalled,
            editableScripts = container.runtimeManager.scriptStore.listScripts()
        )
    }

    fun restartX11(cleanLocks: Boolean = true, forceSoftware: Boolean = false): ActionResult {
        if (cleanLocks) {
            val removed = container.displayBridge.cleanStaleLocksAndSockets(container.paths.tmpDir, 0)
            if (removed.isNotEmpty()) {
                container.runtimeManager.logExternal("[controller] Cleared stale X11 locks: ${removed.joinToString(", ")}")
            }
        }
        container.displayBridge.setConnectionPhase(
            X11ConnectionPhase.STARTING_X11,
            "Restarting embedded X11 host (:0)…",
            socketReady = false
        )
        X11HostService.restart(context, cleanLocks = cleanLocks, forceSoftware = forceSoftware)
        return ActionResult(
            ok = true,
            message = "Restarting X11HostService (cleanLocks=$cleanLocks, software=$forceSoftware)"
        )
    }

    suspend fun retryGpu(targetStack: GpuStack? = null): ActionResult = withContext(Dispatchers.IO) {
        val profile = container.profiler.loadCachedProfile()
        val manifest = container.profiler.loadCachedManifest()
            ?: return@withContext ActionResult(false, "No hardware driver manifest yet; run profiling first.")
        val resolvedStack = targetStack
            ?: rendererOverride
            ?: profile?.let { DriverProfileSelector.select(it).gpuStack }
            ?: manifest.gpuStack

        val reset = container.watchdog.resetForManualRetry(resolvedStack)
        container.bridgeManager.updateGpuStatus(true, BridgeHealth.STARTING, reset.diagnosticMessage)
        container.runtimeManager.logExternal("[controller] Retrying GPU stack: ${resolvedStack.displayName}")

        val decision = container.watchdog.runProbe(resolvedStack)
        container.bridgeManager.updateGpuStatus(true, decision.health, decision.diagnosticMessage)

        val forceSoftware = decision.recommendedStack == GpuStack.LLVMPIPE
        X11HostService.restart(context, cleanLocks = true, forceSoftware = forceSoftware)
        ActionResult(
            ok = decision.health != BridgeHealth.ERROR,
            message = "GPU retry dispatched (${decision.recommendedStack.displayName})",
            detail = decision.diagnosticMessage
        )
    }

    suspend fun launchDesktop(
        preset: String? = null,
        rendererMode: String? = null,
        forceRebootstrap: Boolean = false
    ): ActionResult = withContext(Dispatchers.IO) {
        val resolvedDesktop = when (preset?.trim()?.lowercase()) {
            "lxqt" -> DesktopEnvironment.LXQT
            "xfce4", "xfce" -> DesktopEnvironment.XFCE4
            else -> selectedDesktop
        }
        selectedDesktop = resolvedDesktop

        val parsedRenderer = parseRendererMode(rendererMode)
        if (parsedRenderer != null) {
            rendererOverride = parsedRenderer
        }

        val (profile, manifest) = container.profiler.profileAndPersist(gpuOverride = rendererOverride)
        container.displayBridge.updateSupportedRefreshRates(profile.display.supportedRefreshRates)
        container.bridgeManager.updateAudioConfig(manifest.audioConfig, profile.audio)

        val targetGpuStack = if (parsedRenderer == GpuStack.LLVMPIPE) GpuStack.LLVMPIPE else manifest.gpuStack
        val watchdogDecision = container.watchdog.runProbe(targetGpuStack)
        val forceSoftware = parsedRenderer == GpuStack.LLVMPIPE ||
            watchdogDecision.shouldFallback ||
            watchdogDecision.recommendedStack == GpuStack.LLVMPIPE ||
            container.watchdog.state.value.fallbackActive ||
            manifest.gpuStack == GpuStack.LLVMPIPE
        container.bridgeManager.updateGpuStatus(
            enabled = true,
            health = watchdogDecision.health,
            detail = watchdogDecision.diagnosticMessage
        )

        // Ensure dedicated X11 host service and session foreground service are alive.
        X11HostService.start(context, cleanLocks = true, forceSoftware = forceSoftware)
        FedoraSessionService.start(context)

        val remoteEnv = buildMap {
            putAll(container.remoteConfigManager.packageEnvFor(resolvedDesktop))
            if (!forceSoftware && manifest.gpuStack == GpuStack.VIRGL_ANGLE) {
                putAll(container.remoteConfigManager.parseVirglAngleEnvOverrides())
            }
        }
        val extraFlags = container.remoteConfigManager.parseProotExtraFlags()

        return@withContext try {
            val outcome = container.runtimeManager.installAndLaunch(
                deviceProfile = profile,
                manifest = manifest,
                desktop = resolvedDesktop,
                softwareFallback = forceSoftware,
                forceRebootstrap = forceRebootstrap,
                extraProotFlags = extraFlags,
                extraRuntimeEnv = remoteEnv,
                onBeforeLaunchDisplay = {
                    container.bridgeManager.startEnabledBridges()
                    if (!container.displayBridge.state.value.serverRunning) {
                        X11HostService.restart(context, cleanLocks = true, forceSoftware = forceSoftware)
                    }
                },
                waitForX11Socket = {
                    container.displayBridge.awaitX11SocketReady(
                        sharedTmpDir = container.paths.tmpDir,
                        displayNumber = 0,
                        timeoutMs = 12_000L,
                        isProcessAlive = { true }
                    )
                }
            )
            ActionResult(
                ok = true,
                message = "Launched ${resolvedDesktop.displayName} (${outcome.runtimeMode.displayName})",
                detail = if (forceSoftware) "Renderer: llvmpipe (software)" else "Renderer: ${manifest.gpuStack.displayName}"
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            Log.w(TAG, "launchDesktop failed: $msg", t)
            ActionResult(ok = false, message = "Launch failed: $msg")
        }
    }

    suspend fun shutdownDesktop(forceKill: Boolean = false): ActionResult = withContext(Dispatchers.IO) {
        container.runtimeManager.logExternal("[controller] Shutting down workspace (forceKill=$forceKill)")
        FedoraSessionService.stop(context)
        container.runtimeManager.stopSession(force = forceKill)
        container.bridgeManager.stopAll()
        container.displayBridge.stopEmbeddedServer(sharedTmpDir = container.paths.tmpDir, cleanLocks = true)
        X11HostService.stop(context)
        ActionResult(
            ok = true,
            message = if (forceKill) "Force-killed PRoot/X11 and cleared Display :0 locks" else "Workspace shut down cleanly"
        )
    }

    fun readRuntimeScript(scriptName: String): Result<String> =
        container.runtimeManager.scriptStore.readScript(scriptName)

    fun updateRuntimeScript(scriptName: String, content: String): Result<ScriptUpdateResult> {
        val result = container.runtimeManager.scriptStore.updateScript(
            scriptName = scriptName,
            content = content,
            rootfsDir = container.paths.rootfsDir
        )
        result.onSuccess { updated ->
            container.runtimeManager.logExternal(
                "[controller] Patched script ${updated.scriptName} (sha256=${updated.sha256.take(10)}, backup=${updated.backupPath ?: "none"})"
            )
        }
        return result
    }

    suspend fun runDiagnosticCommand(command: String): CommandExecutionResult = withContext(Dispatchers.IO) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) {
            return@withContext CommandExecutionResult(-1, listOf("Command cannot be empty."))
        }
        if (isBlockedDestructiveCommand(trimmed)) {
            return@withContext CommandExecutionResult(
                exitCode = 126,
                outputLines = listOf("Blocked potentially destructive command for safety: $trimmed")
            )
        }
        val manifest = container.profiler.loadCachedManifest()
            ?: container.profiler.profileAndPersist(gpuOverride = rendererOverride).second
        val (code, lines) = container.runtimeManager.runDiagnosticCommand(trimmed, manifest)
        CommandExecutionResult(exitCode = code, outputLines = lines)
    }

    companion object {
        private const val TAG = "ActionController"

        fun parseRendererMode(raw: String?): GpuStack? = when (raw?.trim()?.lowercase()) {
            "llvmpipe", "software", "cpu" -> GpuStack.LLVMPIPE
            "virgl", "virgl_vulkan", "virgl_angle", "mali" -> GpuStack.VIRGL_ANGLE
            "turnip", "turnip_zink", "zink", "adreno" -> GpuStack.TURNIP_ZINK
            else -> null
        }

        fun isBlockedDestructiveCommand(command: String): Boolean {
            val lower = command.lowercase()
            return Regex(
                """\brm\b(?=[^\n;&|]*(\s-[a-z]*r|\s--recursive))[^\n;&|]*\s+(/|/\*|/root|/home|/storage)(?=$|[\s/;&|])"""
            ).containsMatchIn(lower) ||
                lower.contains("mkfs.") ||
                (lower.contains("dd if=") && lower.contains("of=/dev/")) ||
                lower.contains(":(){ :|:& };:")
        }
    }
}
