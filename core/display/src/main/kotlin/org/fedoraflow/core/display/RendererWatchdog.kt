package org.fedoraflow.core.display

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import org.fedoraflow.core.model.GpuStack
import java.io.File
import java.util.Properties

/**
 * Outcome returned by a renderer probe executed before or during X11 desktop startup.
 */
sealed interface RendererProbeResult {
    data class Success(val rendererInfo: String = "") : RendererProbeResult
    data class Failure(val reason: String) : RendererProbeResult
    data class Crash(val reason: String, val exitCodeOrSignal: Int? = null) : RendererProbeResult
}

/**
 * Decision emitted by [RendererWatchdog] after inspecting a probe result, crash, or timeout.
 */
data class WatchdogDecision(
    val recommendedStack: GpuStack,
    val shouldFallback: Boolean,
    val health: BridgeHealth,
    val diagnosticMessage: String
)

/**
 * Configurable failure tolerance and timeout policy for [RendererWatchdog].
 */
data class WatchdogPolicy(
    val maxConsecutiveFailures: Int = 2,
    val startupTimeoutMs: Long = 8_000L,
    val fallbackStack: GpuStack = GpuStack.LLVMPIPE
) {
    init {
        require(maxConsecutiveFailures >= 1) { "maxConsecutiveFailures must be >= 1" }
        require(startupTimeoutMs > 0L) { "startupTimeoutMs must be > 0" }
    }
}

/**
 * Persisted watchdog snapshot surviving session restarts so repeatedly crashing hardware
 * drivers automatically stay on [GpuStack.LLVMPIPE] until the user manually retries.
 */
data class PersistedWatchdogRecord(
    val requestedStack: GpuStack,
    val activeStack: GpuStack,
    val consecutiveFailures: Int,
    val fallbackActive: Boolean,
    val diagnosticMessage: String,
    val lastUpdatedEpochMs: Long
)

/**
 * Storage contract for persisting GPU watchdog failure state across restarts.
 */
interface WatchdogStateStore {
    fun load(): PersistedWatchdogRecord?
    fun save(record: PersistedWatchdogRecord)
    fun clear()
}

/**
 * Default in-memory [WatchdogStateStore] ideal for ephemeral sessions and JVM unit tests.
 */
class InMemoryWatchdogStateStore : WatchdogStateStore {
    @Volatile
    private var record: PersistedWatchdogRecord? = null

    override fun load(): PersistedWatchdogRecord? = record

    override fun save(record: PersistedWatchdogRecord) {
        this.record = record
    }

    override fun clear() {
        record = null
    }
}

/**
 * File-backed [WatchdogStateStore] using Java [Properties] so no Android context is required.
 */
class FileWatchdogStateStore(private val file: File) : WatchdogStateStore {
    override fun load(): PersistedWatchdogRecord? = runCatching {
        if (!file.isFile) return null
        val props = Properties()
        file.inputStream().use { props.load(it) }
        val requested = props.getProperty("requestedStack")?.let { runCatching { GpuStack.valueOf(it) }.getOrNull() }
            ?: return null
        val active = props.getProperty("activeStack")?.let { runCatching { GpuStack.valueOf(it) }.getOrNull() }
            ?: requested
        val failures = props.getProperty("consecutiveFailures")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val fallback = props.getProperty("fallbackActive")?.toBooleanStrictOrNull() ?: false
        val diagnostic = props.getProperty("diagnosticMessage").orEmpty()
        val updated = props.getProperty("lastUpdatedEpochMs")?.toLongOrNull() ?: 0L
        PersistedWatchdogRecord(
            requestedStack = requested,
            activeStack = active,
            consecutiveFailures = failures,
            fallbackActive = fallback,
            diagnosticMessage = diagnostic,
            lastUpdatedEpochMs = updated
        )
    }.getOrNull()

    override fun save(record: PersistedWatchdogRecord) {
        runCatching {
            file.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("requestedStack", record.requestedStack.name)
                setProperty("activeStack", record.activeStack.name)
                setProperty("consecutiveFailures", record.consecutiveFailures.toString())
                setProperty("fallbackActive", record.fallbackActive.toString())
                setProperty("diagnosticMessage", record.diagnosticMessage)
                setProperty("lastUpdatedEpochMs", record.lastUpdatedEpochMs.toString())
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use { props.store(it, "FedoraFlow RendererWatchdog state") }
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    override fun clear() {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }
}

/**
 * Live state exposed by [RendererWatchdog] to the UI and bridge telemetry.
 */
data class WatchdogState(
    val requestedStack: GpuStack = GpuStack.LLVMPIPE,
    val activeStack: GpuStack = GpuStack.LLVMPIPE,
    val health: BridgeHealth = BridgeHealth.STOPPED,
    val consecutiveFailures: Int = 0,
    val fallbackActive: Boolean = false,
    val diagnosticMessage: String = "Awaiting GPU renderer initialization",
    val lastUpdatedEpochMs: Long = 0L,
    val lastInitDurationMs: Long? = null
) {
    /**
     * Converts current watchdog health into the frozen [BridgeItemStatus] telemetry contract.
     */
    fun toBridgeItemStatus(): BridgeItemStatus = BridgeItemStatus(
        name = "GPU Acceleration",
        enabled = true,
        health = health,
        detail = buildString {
            append(activeStack.displayName)
            if (fallbackActive) {
                append(" [Fallback from ${requestedStack.displayName}]")
            }
            if (diagnosticMessage.isNotBlank()) {
                append(" — ")
                append(diagnosticMessage)
            }
        }
    )
}

/**
 * Crash-safe GPU renderer watchdog with pure Kotlin logic, injectable clock, and injectable
 * probe callback.
 *
 * Fallback guarantees (never throws or crashes the desktop session):
 * - Hardware init failure ([RendererProbeResult.Failure] or thrown exception) immediately
 *   recommends [GpuStack.LLVMPIPE] and sets [BridgeHealth.DEGRADED].
 * - Hardware crash ([RendererProbeResult.Crash] or [reportCrash]) tracks consecutive crashes
 *   and automatically switches to [GpuStack.LLVMPIPE] with [BridgeHealth.DEGRADED] on reaching
 *   [WatchdogPolicy.maxConsecutiveFailures] (default: 2).
 * - Startup timeout ([checkTimeout] or slow probe exceeding [WatchdogPolicy.startupTimeoutMs])
 *   immediately recommends [GpuStack.LLVMPIPE] and sets [BridgeHealth.DEGRADED].
 * - Persists failure state via [WatchdogStateStore] until [resetForManualRetry] is invoked.
 */
class RendererWatchdog(
    initialRequestedStack: GpuStack = GpuStack.LLVMPIPE,
    private val policy: WatchdogPolicy = WatchdogPolicy(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val stateStore: WatchdogStateStore = InMemoryWatchdogStateStore(),
    private val probe: (GpuStack) -> RendererProbeResult = { RendererProbeResult.Success("probe-skipped") }
) {
    private val lock = Any()
    private var initStartedAtMs: Long? = null
    private val _state: MutableStateFlow<WatchdogState>

    val state: StateFlow<WatchdogState>
        get() = _state.asStateFlow()

    init {
        val persisted = stateStore.load()
        val initial = if (persisted != null && persisted.requestedStack == initialRequestedStack) {
            WatchdogState(
                requestedStack = persisted.requestedStack,
                activeStack = persisted.activeStack,
                health = if (persisted.fallbackActive) BridgeHealth.DEGRADED else BridgeHealth.STOPPED,
                consecutiveFailures = persisted.consecutiveFailures,
                fallbackActive = persisted.fallbackActive,
                diagnosticMessage = persisted.diagnosticMessage.ifBlank {
                    if (persisted.fallbackActive) {
                        "Using ${persisted.activeStack.displayName} after previous GPU failure"
                    } else {
                        "Awaiting GPU renderer initialization"
                    }
                },
                lastUpdatedEpochMs = persisted.lastUpdatedEpochMs
            )
        } else {
            WatchdogState(
                requestedStack = initialRequestedStack,
                activeStack = initialRequestedStack,
                health = BridgeHealth.STOPPED,
                lastUpdatedEpochMs = clockMs()
            )
        }
        _state = MutableStateFlow(initial)
    }

    /**
     * Marks renderer initialization as starting for [requestedStack].
     * If a persisted fallback is already latched for the same hardware stack, immediately
     * returns a fallback recommendation pointing at [WatchdogPolicy.fallbackStack].
     */
    fun beginInitialization(requestedStack: GpuStack): WatchdogDecision = synchronized(lock) {
        val now = clockMs()
        val current = _state.value

        if (requestedStack != policy.fallbackStack &&
            current.requestedStack == requestedStack &&
            current.fallbackActive
        ) {
            val message = "Hardware renderer paused after prior failure; using ${policy.fallbackStack.displayName}. Tap Retry GPU to reset."
            val updated = current.copy(
                activeStack = policy.fallbackStack,
                health = BridgeHealth.DEGRADED,
                diagnosticMessage = message,
                lastUpdatedEpochMs = now
            )
            _state.value = updated
            persist(updated)
            return@synchronized WatchdogDecision(
                recommendedStack = policy.fallbackStack,
                shouldFallback = true,
                health = BridgeHealth.DEGRADED,
                diagnosticMessage = message
            )
        }

        val switchingStack = current.requestedStack != requestedStack
        val nextFailures = if (switchingStack) 0 else current.consecutiveFailures
        val nextFallback = if (switchingStack) false else current.fallbackActive
        val nextActive = if (nextFallback) policy.fallbackStack else requestedStack
        initStartedAtMs = now

        val message = "Initializing ${nextActive.displayName}"
        val updated = WatchdogState(
            requestedStack = requestedStack,
            activeStack = nextActive,
            health = BridgeHealth.STARTING,
            consecutiveFailures = nextFailures,
            fallbackActive = nextFallback,
            diagnosticMessage = message,
            lastUpdatedEpochMs = now,
            lastInitDurationMs = null
        )
        _state.value = updated
        return@synchronized WatchdogDecision(
            recommendedStack = nextActive,
            shouldFallback = nextFallback,
            health = BridgeHealth.STARTING,
            diagnosticMessage = message
        )
    }

    /**
     * Runs the injected [probe] safely for [requestedStack], catching exceptions and linkage
     * errors, enforcing [WatchdogPolicy.startupTimeoutMs], and automatically emitting a
     * software fallback decision when hardware acceleration fails.
     */
    fun runProbe(requestedStack: GpuStack): WatchdogDecision {
        val startDecision = beginInitialization(requestedStack)
        if (startDecision.shouldFallback && requestedStack != policy.fallbackStack) {
            return startDecision
        }

        val stackToProbe = startDecision.recommendedStack
        val result = try {
            probe(stackToProbe)
        } catch (t: Throwable) {
            RendererProbeResult.Failure(
                reason = "Renderer probe threw ${t::class.java.simpleName}: ${t.message ?: "unknown error"}"
            )
        }

        val timeoutDecision = checkTimeout()
        if (timeoutDecision.shouldFallback) {
            return timeoutDecision
        }

        return when (result) {
            is RendererProbeResult.Success -> reportSuccess(result.rendererInfo)
            is RendererProbeResult.Failure -> reportInitFailure(result.reason)
            is RendererProbeResult.Crash -> reportCrash(result.reason, result.exitCodeOrSignal)
        }
    }

    /**
     * Records a successful renderer initialization for the active stack.
     * Preserves [BridgeHealth.DEGRADED] if running under automatic software fallback.
     */
    fun reportSuccess(rendererInfo: String = ""): WatchdogDecision = synchronized(lock) {
        val now = clockMs()
        val elapsed = initStartedAtMs?.let { (now - it).coerceAtLeast(0L) }
        initStartedAtMs = null

        val current = _state.value
        val health = if (current.fallbackActive) BridgeHealth.DEGRADED else BridgeHealth.ACTIVE
        val message = when {
            current.fallbackActive && rendererInfo.isNotBlank() ->
                "Software fallback active ($rendererInfo)"
            current.fallbackActive ->
                "Software fallback active (${current.activeStack.displayName})"
            rendererInfo.isNotBlank() ->
                "Active ($rendererInfo)"
            else ->
                "Active (${current.activeStack.displayName})"
        }
        val updated = current.copy(
            health = health,
            consecutiveFailures = if (current.fallbackActive) current.consecutiveFailures else 0,
            diagnosticMessage = message,
            lastUpdatedEpochMs = now,
            lastInitDurationMs = elapsed
        )
        _state.value = updated
        if (current.fallbackActive) {
            persist(updated)
        } else {
            stateStore.clear()
        }
        return@synchronized WatchdogDecision(
            recommendedStack = updated.activeStack,
            shouldFallback = updated.fallbackActive,
            health = updated.health,
            diagnosticMessage = message
        )
    }

    /**
     * Records a renderer initialization failure. On hardware stacks this immediately triggers
     * fallback to [WatchdogPolicy.fallbackStack] with [BridgeHealth.DEGRADED].
     */
    fun reportInitFailure(reason: String): WatchdogDecision = synchronized(lock) {
        val now = clockMs()
        val elapsed = initStartedAtMs?.let { (now - it).coerceAtLeast(0L) }
        initStartedAtMs = null

        val current = _state.value
        val failures = current.consecutiveFailures + 1
        val sanitized = reason.ifBlank { "Unknown renderer initialization failure" }

        if (current.activeStack != policy.fallbackStack) {
            val message = "GPU init failed for ${current.activeStack.displayName}: $sanitized. Falling back to ${policy.fallbackStack.displayName}."
            val updated = current.copy(
                activeStack = policy.fallbackStack,
                health = BridgeHealth.DEGRADED,
                consecutiveFailures = failures,
                fallbackActive = true,
                diagnosticMessage = message,
                lastUpdatedEpochMs = now,
                lastInitDurationMs = elapsed
            )
            _state.value = updated
            persist(updated)
            return@synchronized WatchdogDecision(
                recommendedStack = policy.fallbackStack,
                shouldFallback = true,
                health = BridgeHealth.DEGRADED,
                diagnosticMessage = message
            )
        }

        val message = "Software renderer failed to initialize: $sanitized"
        val updated = current.copy(
            health = BridgeHealth.ERROR,
            consecutiveFailures = failures,
            diagnosticMessage = message,
            lastUpdatedEpochMs = now,
            lastInitDurationMs = elapsed
        )
        _state.value = updated
        persist(updated)
        return@synchronized WatchdogDecision(
            recommendedStack = policy.fallbackStack,
            shouldFallback = false,
            health = BridgeHealth.ERROR,
            diagnosticMessage = message
        )
    }

    /**
     * Records a renderer crash (e.g., SIGSEGV/SIGABRT or abnormal X11 exit).
     * Automatically falls back to [WatchdogPolicy.fallbackStack] with [BridgeHealth.DEGRADED]
     * once consecutive crashes reach [WatchdogPolicy.maxConsecutiveFailures].
     */
    fun reportCrash(reason: String, exitCodeOrSignal: Int? = null): WatchdogDecision = synchronized(lock) {
        val now = clockMs()
        val elapsed = initStartedAtMs?.let { (now - it).coerceAtLeast(0L) }
        initStartedAtMs = null

        val current = _state.value
        val failures = current.consecutiveFailures + 1
        val codeSuffix = exitCodeOrSignal?.let { " (code/signal $it)" }.orEmpty()
        val sanitized = reason.ifBlank { "Renderer process exited unexpectedly" } + codeSuffix

        if (current.activeStack != policy.fallbackStack) {
            if (failures >= policy.maxConsecutiveFailures) {
                val message = "GPU renderer crashed $failures consecutive times: $sanitized. Falling back to ${policy.fallbackStack.displayName}."
                val updated = current.copy(
                    activeStack = policy.fallbackStack,
                    health = BridgeHealth.DEGRADED,
                    consecutiveFailures = failures,
                    fallbackActive = true,
                    diagnosticMessage = message,
                    lastUpdatedEpochMs = now,
                    lastInitDurationMs = elapsed
                )
                _state.value = updated
                persist(updated)
                return@synchronized WatchdogDecision(
                    recommendedStack = policy.fallbackStack,
                    shouldFallback = true,
                    health = BridgeHealth.DEGRADED,
                    diagnosticMessage = message
                )
            }

            val message = "GPU renderer crash $failures/${policy.maxConsecutiveFailures}: $sanitized. Will retry ${current.activeStack.displayName}."
            val updated = current.copy(
                health = BridgeHealth.DEGRADED,
                consecutiveFailures = failures,
                fallbackActive = false,
                diagnosticMessage = message,
                lastUpdatedEpochMs = now,
                lastInitDurationMs = elapsed
            )
            _state.value = updated
            persist(updated)
            return@synchronized WatchdogDecision(
                recommendedStack = current.activeStack,
                shouldFallback = false,
                health = BridgeHealth.DEGRADED,
                diagnosticMessage = message
            )
        }

        val message = "Software renderer crashed ($failures): $sanitized"
        val updated = current.copy(
            health = BridgeHealth.ERROR,
            consecutiveFailures = failures,
            diagnosticMessage = message,
            lastUpdatedEpochMs = now,
            lastInitDurationMs = elapsed
        )
        _state.value = updated
        persist(updated)
        return@synchronized WatchdogDecision(
            recommendedStack = policy.fallbackStack,
            shouldFallback = false,
            health = BridgeHealth.ERROR,
            diagnosticMessage = message
        )
    }

    /**
     * Checks whether the current [BridgeHealth.STARTING] initialization exceeded
     * [WatchdogPolicy.startupTimeoutMs]. If so, transitions hardware stacks cleanly to
     * [WatchdogPolicy.fallbackStack] with [BridgeHealth.DEGRADED].
     */
    fun checkTimeout(): WatchdogDecision = synchronized(lock) {
        val current = _state.value
        val startedAt = initStartedAtMs ?: return@synchronized WatchdogDecision(
            recommendedStack = current.activeStack,
            shouldFallback = current.fallbackActive,
            health = current.health,
            diagnosticMessage = current.diagnosticMessage
        )

        val now = clockMs()
        val elapsed = (now - startedAt).coerceAtLeast(0L)
        if (current.health != BridgeHealth.STARTING || elapsed < policy.startupTimeoutMs) {
            return@synchronized WatchdogDecision(
                recommendedStack = current.activeStack,
                shouldFallback = current.fallbackActive,
                health = current.health,
                diagnosticMessage = current.diagnosticMessage
            )
        }

        initStartedAtMs = null
        val failures = current.consecutiveFailures + 1
        if (current.activeStack != policy.fallbackStack) {
            val message = "GPU renderer timed out after ${elapsed}ms (limit ${policy.startupTimeoutMs}ms). Falling back to ${policy.fallbackStack.displayName}."
            val updated = current.copy(
                activeStack = policy.fallbackStack,
                health = BridgeHealth.DEGRADED,
                consecutiveFailures = failures,
                fallbackActive = true,
                diagnosticMessage = message,
                lastUpdatedEpochMs = now,
                lastInitDurationMs = elapsed
            )
            _state.value = updated
            persist(updated)
            return@synchronized WatchdogDecision(
                recommendedStack = policy.fallbackStack,
                shouldFallback = true,
                health = BridgeHealth.DEGRADED,
                diagnosticMessage = message
            )
        }

        val message = "Software renderer timed out after ${elapsed}ms (limit ${policy.startupTimeoutMs}ms)."
        val updated = current.copy(
            health = BridgeHealth.ERROR,
            consecutiveFailures = failures,
            diagnosticMessage = message,
            lastUpdatedEpochMs = now,
            lastInitDurationMs = elapsed
        )
        _state.value = updated
        persist(updated)
        return@synchronized WatchdogDecision(
            recommendedStack = policy.fallbackStack,
            shouldFallback = false,
            health = BridgeHealth.ERROR,
            diagnosticMessage = message
        )
    }

    /**
     * Clears failure history and persisted fallback state so the user can manually retry GPU
     * acceleration (optionally targeting a new [targetStack]).
     */
    fun resetForManualRetry(targetStack: GpuStack? = null): WatchdogState = synchronized(lock) {
        initStartedAtMs = null
        stateStore.clear()
        val nextStack = targetStack ?: _state.value.requestedStack
        val reset = WatchdogState(
            requestedStack = nextStack,
            activeStack = nextStack,
            health = BridgeHealth.STOPPED,
            consecutiveFailures = 0,
            fallbackActive = false,
            diagnosticMessage = "Reset complete; ready to retry ${nextStack.displayName}",
            lastUpdatedEpochMs = clockMs(),
            lastInitDurationMs = null
        )
        _state.value = reset
        return@synchronized reset
    }

    private fun persist(state: WatchdogState) {
        stateStore.save(
            PersistedWatchdogRecord(
                requestedStack = state.requestedStack,
                activeStack = state.activeStack,
                consecutiveFailures = state.consecutiveFailures,
                fallbackActive = state.fallbackActive,
                diagnosticMessage = state.diagnosticMessage,
                lastUpdatedEpochMs = state.lastUpdatedEpochMs
            )
        )
    }
}
