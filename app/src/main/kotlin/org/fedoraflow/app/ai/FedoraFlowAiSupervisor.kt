package org.fedoraflow.app.ai

import android.content.Context
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.fedoraflow.app.controller.FedoraFlowActionController
import org.fedoraflow.app.firebase.DiagnosticsUploader
import org.fedoraflow.app.firebase.RemoteConfigManager
import org.fedoraflow.core.model.DeviceProfile
import java.util.concurrent.atomic.AtomicInteger

data class AiChatMessage(
    val id: Long,
    val role: String, // "user", "assistant", "tool"
    val text: String
)

data class AiRepairStatus(
    val active: Boolean = false,
    val attempt: Int = 0,
    val maxAttempts: Int = 3,
    val trigger: String? = null,
    val steps: List<String> = emptyList(),
    val summary: String? = null,
    val succeeded: Boolean? = null,
    val firebaseAiActive: Boolean = false
)

/**
 * Embedded autonomous supervisor backed by **Firebase AI Logic (`firebase-ai`)** Gemini Function
 * Calling tools mapped directly onto [FedoraFlowActionController].
 *
 * When `google-services.json` is not configured yet (or offline), runs deterministic local
 * self-healing heuristics and clearly notes fallback status so the app remains stable.
 */
class FedoraFlowAiSupervisor(
    private val context: Context,
    private val controller: FedoraFlowActionController,
    private val remoteConfig: RemoteConfigManager,
    private val diagnosticsUploader: DiagnosticsUploader,
    private val profileProvider: () -> DeviceProfile?,
    private val scriptHashesProvider: () -> Map<String, String>
) {
    private val _autoHealEnabled = MutableStateFlow(true)
    val autoHealEnabled: StateFlow<Boolean> = _autoHealEnabled.asStateFlow()

    private val _repairStatus = MutableStateFlow(AiRepairStatus())
    val repairStatus: StateFlow<AiRepairStatus> = _repairStatus.asStateFlow()

    private val _messages = MutableStateFlow(
        listOf(
            AiChatMessage(
                id = 1L,
                role = "assistant",
                text = "FedoraFlow AI Supervisor ready. Ask me to inspect Stage Console logs, restart X11 (:0), switch renderer to llvmpipe, patch bootstrap scripts, or launch XFCE4/LXQt."
            )
        )
    )
    val messages: StateFlow<List<AiChatMessage>> = _messages.asStateFlow()

    private val _isChatBusy = MutableStateFlow(false)
    val isChatBusy: StateFlow<Boolean> = _isChatBusy.asStateFlow()

    private val launchRetryCounter = AtomicInteger(0)
    private var nextMsgId = 2L
    private val json = Json { ignoreUnknownKeys = true }

    val isFirebaseAiReady: Boolean
        get() = runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)

    fun setAutoHealEnabled(enabled: Boolean) {
        _autoHealEnabled.value = enabled
    }

    fun resetRetryBudget() {
        launchRetryCounter.set(0)
        _repairStatus.update {
            if (!it.active) it.copy(attempt = 0, steps = emptyList(), summary = null, succeeded = null, trigger = null)
            else it
        }
    }

    fun dismissRepairCard() {
        if (!_repairStatus.value.active) {
            _repairStatus.value = AiRepairStatus(firebaseAiActive = isFirebaseAiReady)
        }
    }

    /**
     * Autonomous Auto-Heal entrypoint invoked when setup, X11, GPU acceleration, or desktop launch
     * fails (exit code 127, exit code 1, missing package, or X11 socket timeout).
     * Hard-capped at 3 automatic attempts per launch cycle.
     */
    suspend fun onFailureDetected(
        trigger: String,
        errorSummary: String,
        throwable: Throwable? = null
    ) = withContext(Dispatchers.IO) {
        if (!_autoHealEnabled.value) return@withContext
        val maxRetries = remoteConfig.config.value.autoHealMaxRetries.coerceIn(1, 3)
        val attempt = launchRetryCounter.incrementAndGet()

        if (attempt > maxRetries) {
            val status = controller.getStatus()
            val report = diagnosticsUploader.buildReport(
                failureCategory = "auto_heal_exhausted_$trigger",
                summary = "$errorSummary (exceeded $maxRetries auto-heal attempts)",
                deviceProfile = profileProvider(),
                activeRenderer = status.activeRendererMode,
                activeScriptHashes = scriptHashesProvider(),
                x11SocketStatus = if (status.x11SocketExists) "exists:${status.x11SocketPath}" else "missing:${status.x11SocketPath}",
                x11Phase = status.x11Phase,
                autoHealAttempts = maxRetries,
                logs = controller.getStageConsoleLogs(200),
                throwable = throwable
            )
            diagnosticsUploader.recordAndUpload(report)
            _repairStatus.value = AiRepairStatus(
                active = false,
                attempt = maxRetries,
                maxAttempts = maxRetries,
                trigger = trigger,
                steps = _repairStatus.value.steps + "Reached 3-strike cap; diagnostic snapshot queued for fedoraflow_diagnostics.",
                summary = "Auto-Heal exhausted ($maxRetries/$maxRetries). Open AI Drawer for manual inspection.",
                succeeded = false,
                firebaseAiActive = isFirebaseAiReady
            )
            return@withContext
        }

        val steps = mutableListOf("Attempt $attempt/$maxRetries triggered by $trigger")
        _repairStatus.value = AiRepairStatus(
            active = true,
            attempt = attempt,
            maxAttempts = maxRetries,
            trigger = trigger,
            steps = steps,
            summary = "Diagnosing: $errorSummary",
            succeeded = null,
            firebaseAiActive = isFirebaseAiReady
        )

        val logs = controller.getStageConsoleLogs(100)
        val stateJson = json.encodeToString(
            org.fedoraflow.app.controller.WorkspaceStatusSnapshot.serializer(),
            controller.getStatus()
        )
        val prompt = buildString {
            appendLine("AUTO-HEAL TRIGGER: $trigger (attempt $attempt/$maxRetries)")
            appendLine("ERROR: $errorSummary")
            appendLine("WORKSPACE_STATE: $stateJson")
            appendLine("STAGE_CONSOLE_TAIL (last ${logs.size} lines):")
            logs.forEach { appendLine(it) }
            appendLine("Diagnose the exact root cause, apply the minimal safe fix using your tools (clean locks/restart X11, switch renderer to llvmpipe, or patch bootstrap script), and retry launch once if appropriate.")
        }

        try {
            val reply = if (isFirebaseAiReady) {
                runFirebaseAiAgentLoop(prompt) { stepMsg ->
                    steps += stepMsg
                    _repairStatus.update { it.copy(steps = steps.toList()) }
                }
            } else {
                runLocalDeterministicHeal(trigger, errorSummary) { stepMsg ->
                    steps += stepMsg
                    _repairStatus.update { it.copy(steps = steps.toList()) }
                }
            }
            _repairStatus.update {
                it.copy(
                    active = false,
                    steps = steps.toList(),
                    summary = reply,
                    succeeded = true
                )
            }
            appendMessage("assistant", "[Auto-Heal #$attempt] $reply")
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Auto-Heal attempt $attempt failed", t)
            steps += "Repair error: ${t.message ?: t::class.java.simpleName}"
            _repairStatus.update {
                it.copy(
                    active = false,
                    steps = steps.toList(),
                    summary = "Attempt $attempt failed: ${t.message}",
                    succeeded = false
                )
            }
            if (attempt >= maxRetries) {
                val status = controller.getStatus()
                diagnosticsUploader.recordAndUpload(
                    diagnosticsUploader.buildReport(
                        failureCategory = "auto_heal_exception_$trigger",
                        summary = "$errorSummary | AI exception: ${t.message}",
                        deviceProfile = profileProvider(),
                        activeRenderer = status.activeRendererMode,
                        activeScriptHashes = scriptHashesProvider(),
                        x11SocketStatus = if (status.x11SocketExists) "exists:${status.x11SocketPath}" else "missing:${status.x11SocketPath}",
                        x11Phase = status.x11Phase,
                        autoHealAttempts = attempt,
                        logs = controller.getStageConsoleLogs(200),
                        throwable = t
                    )
                )
            }
        }
    }

    /**
     * Interactive plain-language prompt handler for the workspace AI drawer.
     */
    suspend fun sendUserPrompt(userText: String) = withContext(Dispatchers.IO) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return@withContext
        appendMessage("user", trimmed)
        _isChatBusy.value = true
        try {
            val reply = if (isFirebaseAiReady) {
                runFirebaseAiAgentLoop(trimmed) { toolNote ->
                    appendMessage("tool", toolNote)
                }
            } else {
                handleOfflineCommand(trimmed)
            }
            appendMessage("assistant", reply)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            appendMessage("assistant", "Error contacting AI supervisor: ${t.message ?: t::class.java.simpleName}")
        } finally {
            _isChatBusy.value = false
        }
    }

    private suspend fun runFirebaseAiAgentLoop(
        initialPrompt: String,
        onToolStep: (String) -> Unit
    ): String {
        val cfg = remoteConfig.config.value
        val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
            modelName = cfg.aiModelName,
            tools = listOf(Tool.functionDeclarations(buildToolDeclarations())),
            systemInstruction = content { text(cfg.aiSystemInstruction) }
        )

        val chat = model.startChat()
        var response = chat.sendMessage(initialPrompt)
        var rounds = 0

        while (rounds < MAX_TOOL_ROUNDS) {
            val calls = response.functionCalls
            if (calls.isEmpty()) {
                return response.text?.ifBlank { null } ?: "Done."
            }
            rounds++
            val responseParts = calls.map { call ->
                onToolStep("Tool: ${call.name}(${call.args.entries.joinToString { "${it.key}=${it.value}" }.take(80)})")
                val resultJson = executeToolCall(call.name, call.args)
                FunctionResponsePart(call.name, resultJson, call.id)
            }
            response = chat.sendMessage(
                content("user") {
                    for (rp in responseParts) {
                        part(rp)
                    }
                }
            )
        }
        return response.text?.ifBlank { null } ?: "Completed max tool rounds ($MAX_TOOL_ROUNDS)."
    }

    private fun buildToolDeclarations(): List<FunctionDeclaration> = listOf(
        FunctionDeclaration(
            name = "getStageConsoleLogs",
            description = "Returns the latest Stage Console output lines.",
            parameters = mapOf("tailLines" to Schema.integer("Number of trailing lines to return (1..500)."))
        ),
        FunctionDeclaration(
            name = "getWorkspaceState",
            description = "Returns X11 service status, Display :0 socket status, active PRoot/X11 PIDs, RAM pressure, desktop preset, and GPU/software renderer mode.",
            parameters = emptyMap()
        ),
        FunctionDeclaration(
            name = "restartX11Host",
            description = "Stops the embedded X11 host, optionally clears stale .X0-lock and .X11-unix/X0 files, and restarts X11HostService.",
            parameters = mapOf("cleanLocks" to Schema.boolean("Whether to remove stale Display :0 locks and sockets before starting."))
        ),
        FunctionDeclaration(
            name = "launchFedoraDesktop",
            description = "Launches Fedora desktop with the specified preset and renderer mode.",
            parameters = mapOf(
                "preset" to Schema.enumeration(listOf("xfce4", "lxqt"), "Desktop preset to launch."),
                "rendererMode" to Schema.enumeration(listOf("virgl_vulkan", "turnip_zink", "llvmpipe"), "Renderer stack to use.")
            )
        ),
        FunctionDeclaration(
            name = "shutdownWorkspace",
            description = "Terminates PRoot/X11 processes and resets workspace state.",
            parameters = mapOf("forceKill" to Schema.boolean("Force kill processes immediately if true."))
        ),
        FunctionDeclaration(
            name = "readRuntimeScript",
            description = "Reads an editable runtime/bootstrap script strictly inside filesDir/scripts/.",
            parameters = mapOf("scriptName" to Schema.string("Script filename (e.g. install_xfce4.sh, launch_desktop.sh)."))
        ),
        FunctionDeclaration(
            name = "updateRuntimeScript",
            description = "Patches an editable runtime/bootstrap script inside filesDir/scripts/ (auto-backing up the previous version) and syncs it into rootfs.",
            parameters = mapOf(
                "scriptName" to Schema.string("Script filename (e.g. install_xfce4.sh)."),
                "content" to Schema.string("Full updated script content.")
            )
        ),
        FunctionDeclaration(
            name = "runDiagnosticCommand",
            description = "Runs a safe diagnostic or repair shell command inside the PRoot Fedora environment and streams output to Stage Console.",
            parameters = mapOf("command" to Schema.string("Bash command to execute inside Fedora."))
        )
    )

    private suspend fun executeToolCall(
        name: String,
        args: Map<String, kotlinx.serialization.json.JsonElement>
    ): JsonObject = try {
        when (name) {
            "getStageConsoleLogs" -> {
                val tail = args["tailLines"]?.jsonPrimitive?.intOrNull ?: 100
                val lines = controller.getStageConsoleLogs(tail)
                buildJsonObject {
                    put("count", lines.size)
                    put("lines", buildJsonArray { lines.forEach { add(JsonPrimitive(it)) } })
                }
            }

            "getWorkspaceState" -> {
                val st = controller.getStatus()
                json.encodeToJsonElement(
                    org.fedoraflow.app.controller.WorkspaceStatusSnapshot.serializer(),
                    st
                ) as? JsonObject ?: buildJsonObject { put("ok", true) }
            }

            "restartX11Host" -> {
                val clean = args["cleanLocks"]?.jsonPrimitive?.booleanOrNull ?: true
                val res = controller.restartX11(cleanLocks = clean)
                buildJsonObject {
                    put("ok", res.ok)
                    put("message", res.message)
                }
            }

            "launchFedoraDesktop" -> {
                val preset = args["preset"]?.jsonPrimitive?.contentOrNull
                val renderer = args["rendererMode"]?.jsonPrimitive?.contentOrNull
                val res = controller.launchDesktop(preset = preset, rendererMode = renderer)
                buildJsonObject {
                    put("ok", res.ok)
                    put("message", res.message)
                    put("detail", res.detail)
                }
            }

            "shutdownWorkspace" -> {
                val force = args["forceKill"]?.jsonPrimitive?.booleanOrNull ?: false
                val res = controller.shutdownDesktop(forceKill = force)
                buildJsonObject {
                    put("ok", res.ok)
                    put("message", res.message)
                }
            }

            "readRuntimeScript" -> {
                val scriptName = args["scriptName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                controller.readRuntimeScript(scriptName).fold(
                    onSuccess = { body ->
                        buildJsonObject {
                            put("ok", true)
                            put("scriptName", scriptName)
                            put("content", body.take(24_000))
                        }
                    },
                    onFailure = { err ->
                        buildJsonObject {
                            put("ok", false)
                            put("error", err.message ?: "Failed to read script")
                        }
                    }
                )
            }

            "updateRuntimeScript" -> {
                val scriptName = args["scriptName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                controller.updateRuntimeScript(scriptName, content).fold(
                    onSuccess = { res ->
                        buildJsonObject {
                            put("ok", true)
                            put("scriptName", res.scriptName)
                            put("backupPath", res.backupPath ?: "")
                            put("sha256", res.sha256)
                            put("syncedToRootfs", res.syncedToRootfs)
                        }
                    },
                    onFailure = { err ->
                        buildJsonObject {
                            put("ok", false)
                            put("error", err.message ?: "Failed to update script")
                        }
                    }
                )
            }

            "runDiagnosticCommand" -> {
                val command = args["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val res = controller.runDiagnosticCommand(command)
                buildJsonObject {
                    put("exitCode", res.exitCode)
                    put("outputLines", buildJsonArray { res.outputLines.forEach { add(JsonPrimitive(it)) } })
                }
            }

            else -> buildJsonObject {
                put("ok", false)
                put("error", "Unknown tool: $name")
            }
        }
    } catch (t: Throwable) {
        buildJsonObject {
            put("ok", false)
            put("error", t.message ?: t::class.java.simpleName)
        }
    }

    private suspend fun runLocalDeterministicHeal(
        trigger: String,
        errorSummary: String,
        onStep: (String) -> Unit
    ): String {
        val lower = "$trigger $errorSummary".lowercase()
        onStep("Firebase AI not linked yet; running local deterministic self-heal.")
        return when {
            lower.contains("127") || lower.contains("virgl") || lower.contains("gpu") || lower.contains("socket") -> {
                onStep("Cleaning Display :0 locks and switching renderer to llvmpipe...")
                controller.rendererOverride = org.fedoraflow.core.model.GpuStack.LLVMPIPE
                controller.restartX11(cleanLocks = true, forceSoftware = true)
                "Cleared Display :0 locks and restarted embedded X11 with llvmpipe software rendering."
            }

            lower.contains("xfce") || lower.contains("lxqt") || lower.contains("code 1") -> {
                onStep("Refreshing bootstrap scripts and retrying with Remote Config defaults...")
                val res = controller.launchDesktop(
                    preset = controller.selectedDesktop.id,
                    rendererMode = "llvmpipe",
                    forceRebootstrap = false
                )
                "Local script repair complete: ${res.message}"
            }

            else -> {
                onStep("Restarting X11HostService with clean locks...")
                controller.restartX11(cleanLocks = true, forceSoftware = false)
                "Restarted embedded X11HostService cleanly."
            }
        }
    }

    private suspend fun handleOfflineCommand(text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains("status") || lower.contains("state") -> {
                val s = controller.getStatus()
                "State: X11=${s.x11Phase} (socket=${if (s.x11SocketExists) "ready" else "missing"}), PRoot=${if (s.prootRunning) "running (pid=${s.activeProotPid})" else "stopped"}, renderer=${s.activeRendererMode}, RAM=${s.ramAvailableMiB}/${s.ramTotalMiB} MiB."
            }
            lower.contains("restart") && lower.contains("x11") -> {
                controller.restartX11(cleanLocks = true).message
            }
            lower.contains("llvmpipe") || lower.contains("software") -> {
                controller.retryGpu(org.fedoraflow.core.model.GpuStack.LLVMPIPE).message
            }
            lower.contains("stop") || lower.contains("shutdown") || lower.contains("kill") -> {
                controller.shutdownDesktop(forceKill = lower.contains("force") || lower.contains("kill")).message
            }
            lower.contains("launch") || lower.contains("start") -> {
                val preset = if (lower.contains("lxqt")) "lxqt" else "xfce4"
                controller.launchDesktop(preset = preset).message
            }
            lower.contains("log") -> {
                val tail = controller.getStageConsoleLogs(20)
                if (tail.isEmpty()) "Stage Console is empty." else tail.joinToString("\n")
            }
            else -> "Firebase AI Logic activates once app/google-services.json is linked. In offline mode you can say: \"status\", \"logs\", \"restart x11\", \"switch to llvmpipe\", \"launch xfce4/lxqt\", or \"shutdown\"."
        }
    }

    private fun appendMessage(role: String, text: String) {
        val id = nextMsgId++
        _messages.update { current ->
            (current + AiChatMessage(id = id, role = role, text = text)).takeLast(60)
        }
    }

    companion object {
        private const val MAX_TOOL_ROUNDS = 6
        private const val TAG = "FedoraFlowAiSupervisor"
    }
}
