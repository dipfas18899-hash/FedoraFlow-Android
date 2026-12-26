package org.fedoraflow.core.display

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Build
import android.system.Os
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceView
import android.view.ViewGroup
import com.termux.x11.CmdEntryPoint
import com.termux.x11.LorieView
import com.termux.x11.MainActivity
import com.termux.x11.Prefs
import com.termux.x11.input.InputStub
import com.termux.x11.input.TouchInputHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Explicit Display `:0` handshake lifecycle so UI never hangs silently on `Not connected`.
 */
enum class X11ConnectionPhase(val label: String) {
    STANDBY("Standby"),
    STARTING_X11("Starting X11"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    ERROR("X11 Error")
}

/**
 * Pre-flight binary/library/socket audit run before spawning the embedded X11 subprocess.
 */
data class X11PreflightReport(
    val ok: Boolean,
    val appProcessPath: String,
    val nativeLibraryDir: String,
    val libXlorieLocation: String?,
    val missingItems: List<String>,
    val diagnosticLines: List<String>
)

/**
 * Resolution scaling modes mapped directly onto `:lorie`'s `Prefs.displayResolutionMode` values.
 */
enum class DisplayResolutionMode(val loriePrefValue: String) {
    NATIVE("native"),
    SCALED("scaled"),
    EXACT("exact"),
    CUSTOM("custom")
}

/**
 * Pointer interaction modes mapped directly onto [TouchInputHandler.InputMode] constants.
 */
enum class DisplayTouchMode(val lorieMode: Int, val label: String) {
    TRACKPAD(TouchInputHandler.InputMode.TRACKPAD, "Trackpad"),
    SIMULATED_TOUCH(TouchInputHandler.InputMode.SIMULATED_TOUCH, "Touch-First"),
    DIRECT_TOUCH(TouchInputHandler.InputMode.TOUCH, "Direct Touch")
}

/**
 * Sticky modifier keys exposed for the floating desktop input toolbar.
 */
enum class StickyModifier(val keyCode: Int, val label: String) {
    CTRL(KeyEvent.KEYCODE_CTRL_LEFT, "Ctrl"),
    ALT(KeyEvent.KEYCODE_ALT_LEFT, "Alt"),
    SUPER(KeyEvent.KEYCODE_META_LEFT, "Super"),
    SHIFT(KeyEvent.KEYCODE_SHIFT_LEFT, "Shift")
}

/**
 * Prepared isolated `app_process` command descriptor for launching `com.termux.x11.CmdEntryPoint`.
 */
data class X11ServerCommand(
    val command: List<String>,
    val envVars: Map<String, String>,
    val sharedTmpDir: String,
    val xkbConfigRoot: String
)

/**
 * Observable state of [X11DisplayBridge] consumed by Compose overlays and telemetry UI.
 */
data class DisplayBridgeState(
    val connected: Boolean = false,
    val connectionPhase: X11ConnectionPhase = X11ConnectionPhase.STANDBY,
    val attachedToLorieView: Boolean = false,
    val lorieHostAvailable: Boolean = false,
    val surfaceReady: Boolean = false,
    val serverRunning: Boolean = false,
    val x11SocketReady: Boolean = false,
    val x11SocketPath: String = "",
    val lastExitCode: Int? = null,
    val preflightOk: Boolean = true,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val aspectRatioLabel: String = "—",
    val resolutionMode: DisplayResolutionMode = DisplayResolutionMode.SCALED,
    val displayScalePercent: Int = 100,
    val targetRefreshRateHz: Float = 60f,
    val appliedRefreshRateHz: Float? = null,
    val supportedRefreshRates: List<Float> = listOf(60f),
    val touchMode: DisplayTouchMode = DisplayTouchMode.SIMULATED_TOUCH,
    val clipboardSyncEnabled: Boolean = true,
    val stickyModifiers: Set<StickyModifier> = emptySet(),
    val zoomPercent: Int = 100,
    val lastStatusMessage: String = "X11 host standby"
)

/**
 * Manages lifecycle, high-refresh-rate hints, resolution/DPI scaling, clipboard sync, sticky
 * keys, gamepad/pointer routing, and safe embedded X11 server startup around vendored `:lorie`.
 *
 * Verified `:lorie` host note:
 * [LorieView] dereferences `MainActivity.findActivity(context)` internally inside `updateViewport`,
 * `mSurfaceCallback`, `reloadPreferences`, and `onWindowFocusChanged`. Host [LorieView] inside
 * `com.termux.x11.MainActivity` for full embedded rendering, or launch it via
 * [createLorieActivityIntent].
 */
class X11DisplayBridge(
    initialRefreshRateHz: Float = 60f,
    supportedRefreshRates: List<Float> = listOf(60f, 90f, 120f, 144f)
) {
    private val _state = MutableStateFlow(
        DisplayBridgeState(
            targetRefreshRateHz = initialRefreshRateHz,
            supportedRefreshRates = supportedRefreshRates.ifEmpty { listOf(60f) }.sorted()
        )
    )
    val state: StateFlow<DisplayBridgeState> = _state.asStateFlow()

    @Volatile
    private var lorieView: LorieView? = null

    @Volatile
    private var loriePrefs: Prefs? = null

    @Volatile
    private var touchHandler: TouchInputHandler? = null

    @Volatile
    private var serverProcess: Process? = null

    private var lastDpadX = 0
    private var lastDpadY = 0

    /**
     * Binds an active [LorieView] (and optional [Prefs] / [TouchInputHandler]) to this bridge.
     */
    fun attach(
        view: LorieView,
        prefs: Prefs? = null,
        touchInputHandler: TouchInputHandler? = null
    ) {
        lorieView = view
        loriePrefs = prefs
        touchHandler = touchInputHandler
        val hasMainActivity = MainActivity.findActivity(view.context) != null

        _state.update {
            it.copy(
                attachedToLorieView = true,
                lorieHostAvailable = hasMainActivity,
                connected = runCatching { view.connected() }.getOrDefault(false),
                lastStatusMessage = if (hasMainActivity) {
                    "Attached to embedded LorieView"
                } else {
                    "LorieView requires com.termux.x11.MainActivity host context"
                }
            )
        }

        prefs?.let { applyPreferencesSafely(it) }
        touchInputHandler?.setInputMode(_state.value.touchMode.lorieMode)
        applyFrameRateToAttachedLorieView(_state.value.targetRefreshRateHz)
        triggerCallbackAndConnect()
    }

    /**
     * Detaches the currently bound [LorieView] and releases any latched sticky modifiers cleanly.
     */
    fun detach() {
        releaseAllStickyModifiers()
        lorieView = null
        loriePrefs = null
        touchHandler = null
        _state.update {
            it.copy(
                attachedToLorieView = false,
                connected = false,
                surfaceReady = false,
                lastStatusMessage = "Display bridge detached"
            )
        }
    }

    /**
     * Calls real `:lorie` lifecycle methods [LorieView.triggerCallback] and
     * [LorieView.requestConnection], updating [DisplayBridgeState.connected].
     */
    fun triggerCallbackAndConnect(): Boolean {
        val view = lorieView ?: return false
        return try {
            view.triggerCallback()
            val requested = view.requestConnection()
            val isConnected = view.connected()
            _state.update { current ->
                val nextPhase = when {
                    isConnected -> X11ConnectionPhase.CONNECTED
                    current.serverRunning && current.x11SocketReady -> X11ConnectionPhase.CONNECTING
                    current.serverRunning -> X11ConnectionPhase.STARTING_X11
                    else -> current.connectionPhase
                }
                current.copy(
                    connected = isConnected,
                    connectionPhase = nextPhase,
                    lastStatusMessage = when {
                        isConnected -> "X11 display connected (:0)"
                        requested -> "X11 connection requested; waiting for Display :0"
                        else -> "Waiting for X11 server socket"
                    }
                )
            }
            isConnected
        } catch (t: Throwable) {
            Log.w(TAG, "triggerCallbackAndConnect failed safely", t)
            _state.update {
                it.copy(
                    connected = false,
                    connectionPhase = X11ConnectionPhase.ERROR,
                    lastStatusMessage = "X11 connect deferred: ${t.message ?: t::class.java.simpleName}"
                )
            }
            false
        }
    }

    /**
     * Polls real [LorieView.connected] state and screen aspect ratio without throwing.
     */
    fun refreshConnectionState(): Boolean {
        val view = lorieView ?: return false
        val isConnected = runCatching { view.connected() }.getOrDefault(false)
        val ratioLabel = runCatching { view.screenAspectRatio }
            .getOrNull()
            ?.let { formatAspectRatio(it.numerator, it.denominator) }
        _state.update { current ->
            val nextPhase = when {
                isConnected -> X11ConnectionPhase.CONNECTED
                current.serverRunning && current.x11SocketReady -> X11ConnectionPhase.CONNECTING
                current.serverRunning -> X11ConnectionPhase.STARTING_X11
                current.connectionPhase == X11ConnectionPhase.ERROR -> X11ConnectionPhase.ERROR
                else -> X11ConnectionPhase.STANDBY
            }
            current.copy(
                connected = isConnected,
                connectionPhase = nextPhase,
                aspectRatioLabel = ratioLabel ?: current.aspectRatioLabel,
                lastStatusMessage = if (isConnected && !current.connected) {
                    "X11 display connected (:0)"
                } else {
                    current.lastStatusMessage
                }
            )
        }
        return isConnected
    }

    /**
     * Marks explicit phase transitions driven by `X11HostService` socket polling.
     */
    fun setConnectionPhase(phase: X11ConnectionPhase, message: String, socketReady: Boolean? = null) {
        _state.update { current ->
            current.copy(
                connectionPhase = phase,
                connected = if (phase == X11ConnectionPhase.CONNECTED) true else if (phase == X11ConnectionPhase.STANDBY || phase == X11ConnectionPhase.ERROR) false else current.connected,
                x11SocketReady = socketReady ?: current.x11SocketReady,
                lastStatusMessage = message
            )
        }
    }

    /**
     * Updates stored screen dimensions and human-readable aspect ratio when `:lorie` reports an
     * `inputTransformChanged` callback or when a `SurfaceHolder` changes size.
     */
    fun onViewportChanged(widthPx: Int, heightPx: Int, surfaceReady: Boolean = true) {
        if (widthPx <= 0 || heightPx <= 0) return
        _state.update {
            it.copy(
                surfaceReady = surfaceReady,
                screenWidth = widthPx,
                screenHeight = heightPx,
                aspectRatioLabel = formatAspectRatio(widthPx, heightPx)
            )
        }
    }

    fun onSurfaceDestroyed() {
        _state.update { it.copy(surfaceReady = false) }
    }

    /**
     * Applies [prefs] through real [LorieView.reloadPreferences] and
     * [TouchInputHandler.reloadPreferences] entry points, guarding against non-`LorieApp` contexts.
     */
    fun applyPreferencesSafely(prefs: Prefs) {
        loriePrefs = prefs
        runCatching {
            lorieView?.reloadPreferences(prefs)
        }.onFailure { err ->
            Log.w(TAG, "LorieView.reloadPreferences skipped: ${err.message}")
        }
        runCatching {
            touchHandler?.reloadPreferences(prefs)
        }.onFailure { err ->
            Log.w(TAG, "TouchInputHandler.reloadPreferences skipped: ${err.message}")
        }
    }

    /**
     * Toggles bidirectional clipboard sync via `Prefs.clipboardEnable` +
     * [LorieView.reloadPreferences] (since native `LorieView.setClipboardSyncEnabled` is private).
     */
    fun setClipboardSyncEnabled(enabled: Boolean) {
        _state.update { it.copy(clipboardSyncEnabled = enabled) }
        val prefs = loriePrefs ?: return
        runCatching {
            prefs.putBoolean("clipboardEnable", enabled)
            lorieView?.reloadPreferences(prefs)
            if (enabled) {
                lorieView?.checkForClipboardChange()
            }
        }.onFailure { err ->
            Log.w(TAG, "Clipboard sync update skipped: ${err.message}")
        }
    }

    /**
     * Pushes plain text into Android's [ClipboardManager] and notifies [LorieView] via
     * [LorieView.checkForClipboardChange] so connected X11 clients receive the selection.
     */
    fun pushClipboardText(context: Context, text: String): Boolean = runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        manager.setPrimaryClip(ClipData.newPlainText("FedoraFlow X11", text))
        lorieView?.checkForClipboardChange()
        true
    }.getOrDefault(false)

    /**
     * Updates X11 display scaling and resolution mode (supports 16:10 tablets and portrait phones)
     * using `Prefs` (`PreferenceDataStore` methods so `IntPreference` updates cleanly without a
     * missing `put(int)` method) and triggers [LorieView.triggerCallback] + relayout.
     */
    fun setResolutionScaling(
        mode: DisplayResolutionMode,
        scalePercent: Int = _state.value.displayScalePercent,
        exactOrCustomResolution: String? = null,
        adjustForOrientation: Boolean = true
    ) {
        val clampedScale = scalePercent.coerceIn(30, 300)
        _state.update {
            it.copy(
                resolutionMode = mode,
                displayScalePercent = clampedScale,
                lastStatusMessage = "Display mode: ${mode.name} (${clampedScale}%)"
            )
        }
        val prefs = loriePrefs ?: return
        runCatching {
            prefs.putString("displayResolutionMode", mode.loriePrefValue)
            prefs.putInt("displayScale", clampedScale)
            prefs.putBoolean("adjustResolution", adjustForOrientation)
            if (!exactOrCustomResolution.isNullOrBlank()) {
                when (mode) {
                    DisplayResolutionMode.EXACT ->
                        prefs.putString("displayResolutionExact", exactOrCustomResolution)
                    DisplayResolutionMode.CUSTOM ->
                        prefs.putString("displayResolutionCustom", exactOrCustomResolution)
                    else -> Unit
                }
            }
            lorieView?.reloadPreferences(prefs)
            lorieView?.triggerCallback()
            lorieView?.requestLayout()
        }.onFailure { err ->
            Log.w(TAG, "Resolution update failed safely: ${err.message}")
        }
    }

    /**
     * Switches pointer handling between [DisplayTouchMode.TRACKPAD],
     * [DisplayTouchMode.SIMULATED_TOUCH], and [DisplayTouchMode.DIRECT_TOUCH].
     */
    fun setTouchMode(mode: DisplayTouchMode) {
        _state.update {
            it.copy(
                touchMode = mode,
                lastStatusMessage = "Pointer mode: ${mode.label}"
            )
        }
        runCatching {
            loriePrefs?.putString("touchMode", mode.lorieMode.toString())
            touchHandler?.setInputMode(mode.lorieMode)
        }.onFailure { err ->
            Log.w(TAG, "Touch mode switch failed safely: ${err.message}")
        }
    }

    /**
     * Applies high refresh rate hints (60 / 90 / 120 / 144 Hz) to [surface] using
     * `Surface.setFrameRate` on API 30+ (and the seamless-change 3-arg overload on API 31+).
     */
    fun applyFrameRate(surface: Surface?, requestedHz: Float): Float? {
        val clampedHz = selectBestSupportedRefreshRate(
            requestedHz = requestedHz,
            supportedRates = _state.value.supportedRefreshRates
        )
        _state.update { it.copy(targetRefreshRateHz = clampedHz) }

        if (surface == null || !surface.isValid || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    clampedHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                )
            } else {
                surface.setFrameRate(clampedHz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
            _state.update { it.copy(appliedRefreshRateHz = clampedHz) }
            clampedHz
        }.onFailure { err ->
            Log.w(TAG, "Surface.setFrameRate($clampedHz) skipped: ${err.message}")
        }.getOrNull()
    }

    /**
     * Traverses [LorieView]'s child `SurfaceView`s (`pictureView` and `cursorView`) without
     * reflection and applies the requested refresh rate hint to each valid surface.
     */
    fun applyFrameRateToAttachedLorieView(requestedHz: Float): Float? {
        val root = lorieView ?: return null
        val surfaces = collectChildSurfaceViews(root)
        var applied: Float? = null
        for (sv in surfaces) {
            val result = applyFrameRate(sv.holder.surface, requestedHz)
            if (result != null) applied = result
        }
        return applied
    }

    fun updateSupportedRefreshRates(rates: List<Float>) {
        val sanitized = rates.filter { it > 0f }.distinct().sorted()
        if (sanitized.isEmpty()) return
        _state.update { it.copy(supportedRefreshRates = sanitized) }
    }

    // -------------------------------------------------------------------------
    // Keyboard, sticky modifiers, mouse, zoom, and gamepad helpers
    // -------------------------------------------------------------------------

    fun toggleKeyboardVisible() {
        runCatching { lorieView?.toggleKeyboardVisible() }
            .onFailure { Log.w(TAG, "toggleKeyboardVisible skipped: ${it.message}") }
    }

    fun setKeyboardVisible(visible: Boolean) {
        runCatching { lorieView?.setKeyboardVisible(visible) }
            .onFailure { Log.w(TAG, "setKeyboardVisible skipped: ${it.message}") }
    }

    fun adjustZoom(deltaPercent: Int) {
        val next = (_state.value.zoomPercent + deltaPercent).coerceIn(100, 400)
        _state.update { it.copy(zoomPercent = next) }
        runCatching { lorieView?.adjustRendererZoom(deltaPercent) }
    }

    fun resetZoom() {
        _state.update { it.copy(zoomPercent = 100) }
        runCatching { lorieView?.resetRendererZoom() }
    }

    /**
     * Latches or releases a sticky modifier key (`Ctrl`, `Alt`, `Super`, `Shift`).
     */
    fun toggleStickyModifier(modifier: StickyModifier) {
        val current = _state.value.stickyModifiers
        val pressDown = modifier !in current
        val next = if (pressDown) current + modifier else current - modifier
        _state.update { it.copy(stickyModifiers = next) }
        runCatching {
            lorieView?.sendKeyEvent(0, modifier.keyCode, pressDown)
        }
    }

    /**
     * Releases all currently latched sticky modifier keys so keys never get stuck in X11.
     */
    fun releaseAllStickyModifiers() {
        val active = _state.value.stickyModifiers
        if (active.isEmpty()) return
        val view = lorieView
        active.forEach { modifier ->
            runCatching { view?.sendKeyEvent(0, modifier.keyCode, false) }
        }
        _state.update { it.copy(stickyModifiers = emptySet()) }
    }

    /**
     * Sends a press+release key pair for special keys (`Tab`, `Esc`, `F1..F12`, etc.) and
     * optionally releases latched sticky modifiers afterward.
     */
    fun sendSpecialKey(keyCode: Int, autoReleaseSticky: Boolean = true) {
        val view = lorieView
        if (view != null) {
            runCatching {
                view.sendKeyEvent(0, keyCode, true)
                view.sendKeyEvent(0, keyCode, false)
            }
        }
        if (autoReleaseSticky) {
            releaseAllStickyModifiers()
        }
    }

    fun sendTab() = sendSpecialKey(KeyEvent.KEYCODE_TAB)

    fun sendEscape() = sendSpecialKey(KeyEvent.KEYCODE_ESCAPE)

    /**
     * Sends `F1` through `F12` (`index` in 1..12).
     */
    fun sendFunctionKey(index: Int) {
        require(index in 1..12) { "Function key index must be in 1..12, got $index" }
        val keyCode = KeyEvent.KEYCODE_F1 + (index - 1)
        sendSpecialKey(keyCode)
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        runCatching { lorieView?.sendTextEvent(text.toByteArray(Charsets.UTF_8)) }
    }

    fun sendMouseButton(button: Int, down: Boolean) {
        if (button != InputStub.BUTTON_LEFT &&
            button != InputStub.BUTTON_MIDDLE &&
            button != InputStub.BUTTON_RIGHT
        ) {
            return
        }
        runCatching { lorieView?.sendMouseEvent(0f, 0f, button, down, true) }
    }

    /**
     * Routes hardware keyboard, mouse-button, and gamepad key events into [TouchInputHandler]
     * when attached, or directly to [LorieView.sendKeyEvent].
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val view = lorieView ?: return false
        val handler = touchHandler
        if (handler != null) {
            return runCatching { handler.sendKeyEvent(event) }.getOrDefault(false)
        }
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return false
        }
        val isGamepadOrKbd = event.isFromSource(InputDevice.SOURCE_KEYBOARD) ||
            event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.isFromSource(InputDevice.SOURCE_MOUSE)
        if (!isGamepadOrKbd) return false
        return runCatching {
            view.sendKeyEvent(event.scanCode, event.keyCode, event.action == KeyEvent.ACTION_DOWN)
        }.getOrDefault(false)
    }

    /**
     * Handles gamepad analog sticks / D-pad hats as arrow keys when not consumed by `:lorie`.
     */
    fun handleGenericMotionEvent(event: MotionEvent): Boolean {
        val view = lorieView ?: return false
        val isGamepad = event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.isFromSource(InputDevice.SOURCE_GAMEPAD)
        if (!isGamepad) return false

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val stickX = event.getAxisValue(MotionEvent.AXIS_X)
        val stickY = event.getAxisValue(MotionEvent.AXIS_Y)

        val dirX = axisToDirection(if (abs(hatX) > 0.2f) hatX else stickX)
        val dirY = axisToDirection(if (abs(hatY) > 0.2f) hatY else stickY)

        if (dirX != lastDpadX) {
            if (lastDpadX < 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_LEFT, false)
            if (lastDpadX > 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_RIGHT, false)
            if (dirX < 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_LEFT, true)
            if (dirX > 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_RIGHT, true)
            lastDpadX = dirX
        }
        if (dirY != lastDpadY) {
            if (lastDpadY < 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_UP, false)
            if (lastDpadY > 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_DOWN, false)
            if (dirY < 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_UP, true)
            if (dirY > 0) view.sendKeyEvent(0, KeyEvent.KEYCODE_DPAD_DOWN, true)
            lastDpadY = dirY
        }
        return true
    }

    // -------------------------------------------------------------------------
    // Safe embedded X11 server launch helpers (libXlorie / CmdEntryPoint)
    // -------------------------------------------------------------------------

    /**
     * Builds an isolated `app_process` command launching `com.termux.x11.CmdEntryPoint.main`.
     *
     * Using a separate `app_process` child avoids crashing the UI process: vendored
     * `cmdentrypoint.cpp` overrides `exit()`/`abort()` to call `_exit()` and terminates via
     * `exit(dix_main(...))` when the X server shuts down or hits `FatalError`.
     */
    fun buildServerLaunchCommand(
        context: Context,
        launchConfig: DisplayLaunchConfig,
        sharedTmpDir: File,
        xkbConfigRoot: File,
        runtimeLibDir: File? = null
    ): X11ServerCommand {
        val apkPath = context.packageCodePath
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val appProcessBin = if (File("/system/bin/app_process64").exists()) {
            "/system/bin/app_process64"
        } else {
            "/system/bin/app_process"
        }
        val cmd = buildList {
            add(appProcessBin)
            add("-Djava.class.path=$apkPath")
            add("/")
            add(CmdEntryPoint::class.java.name)
            addAll(launchConfig.x11Args)
        }
        val env = LinkedHashMap<String, String>(launchConfig.envVars)
        env["CLASSPATH"] = apkPath
        env["TMPDIR"] = sharedTmpDir.absolutePath
        env["XDG_RUNTIME_DIR"] = sharedTmpDir.absolutePath
        env["DISPLAY"] = ":0"
        env["XKB_CONFIG_ROOT"] = xkbConfigRoot.absolutePath
        env["FEDORAFLOW_NATIVE_LIB_DIR"] = nativeLibDir
        env["PATH"] = "/system/bin:/system/xbin:/vendor/bin"
        val ldPaths = buildList {
            add(nativeLibDir)
            runtimeLibDir?.let { if (it.isDirectory) add(it.absolutePath) }
            add("/system/lib64")
            add("/system/lib")
            env["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let(::add)
        }.distinct()
        env["LD_LIBRARY_PATH"] = ldPaths.joinToString(":")

        return X11ServerCommand(
            command = cmd,
            envVars = env,
            sharedTmpDir = sharedTmpDir.absolutePath,
            xkbConfigRoot = xkbConfigRoot.absolutePath
        )
    }

    /**
     * Audits required binaries, extracted native libraries, APK fallback payload, writable
     * `TMPDIR/.X11-unix`, and readable `XKB_CONFIG_ROOT` so failures print exact missing paths
     * instead of opaque exit code `127`.
     */
    fun runPreflightCheck(
        context: Context,
        sharedTmpDir: File,
        xkbConfigRoot: File
    ): X11PreflightReport {
        val missing = mutableListOf<String>()
        val diag = mutableListOf<String>()

        val appProcess64 = File("/system/bin/app_process64")
        val appProcess32 = File("/system/bin/app_process")
        val appProcess = when {
            appProcess64.isFile && appProcess64.canExecute() -> appProcess64
            appProcess32.isFile && appProcess32.canExecute() -> appProcess32
            else -> {
                missing += "/system/bin/app_process64"
                diag += "PREFLIGHT MISSING: neither /system/bin/app_process64 nor /system/bin/app_process is executable"
                appProcess64
            }
        }

        val nativeDirPath = context.applicationInfo.nativeLibraryDir.orEmpty()
        val nativeDir = File(nativeDirPath)
        val extractedXlorie = File(nativeDir, "libXlorie.so")
        val apkPath = context.packageCodePath
        val apkHasXlorie = runCatching {
            ZipFile(apkPath).use { zip ->
                zip.getEntry("lib/arm64-v8a/libXlorie.so") != null
            }
        }.getOrDefault(false)

        val libXlorieLocation = when {
            extractedXlorie.isFile -> extractedXlorie.absolutePath
            apkHasXlorie -> "$apkPath!/lib/arm64-v8a/libXlorie.so"
            else -> {
                missing += "$nativeDirPath/libXlorie.so"
                diag += "PREFLIGHT MISSING: libXlorie.so not found in $nativeDirPath or APK ($apkPath)"
                null
            }
        }

        if (extractedXlorie.isFile && !extractedXlorie.canRead()) {
            missing += extractedXlorie.absolutePath
            diag += "PREFLIGHT UNREADABLE: ${extractedXlorie.absolutePath}"
        }

        val tmpReady = ensureDirectory(sharedTmpDir) && ensureDirectory(File(sharedTmpDir, ".X11-unix"))
        if (!tmpReady) {
            missing += "${sharedTmpDir.absolutePath}/.X11-unix"
            diag += "PREFLIGHT UNWRITABLE: ${sharedTmpDir.absolutePath}/.X11-unix"
        }

        if (!xkbConfigRoot.exists() || !xkbConfigRoot.canRead()) {
            missing += xkbConfigRoot.absolutePath
            diag += "PREFLIGHT MISSING: XKB_CONFIG_ROOT unreadable at ${xkbConfigRoot.absolutePath}"
        }

        diag += "PREFLIGHT: app_process=${appProcess.absolutePath} (ok=${appProcess.canExecute()}), " +
            "nativeLibraryDir=$nativeDirPath, libXlorie=${libXlorieLocation ?: "MISSING"}, " +
            "TMPDIR=${sharedTmpDir.absolutePath}, XKB=${xkbConfigRoot.absolutePath}"

        return X11PreflightReport(
            ok = missing.isEmpty(),
            appProcessPath = appProcess.absolutePath,
            nativeLibraryDir = nativeDirPath,
            libXlorieLocation = libXlorieLocation,
            missingItems = missing,
            diagnosticLines = diag
        )
    }

    /**
     * Deletes stale Display locks and sockets (`${sharedTmpDir}/.X0-lock` and `.X11-unix/X0`).
     */
    fun cleanStaleLocksAndSockets(sharedTmpDir: File, displayNumber: Int = 0): List<String> =
        cleanStaleLocksAndSocketsStatic(sharedTmpDir, displayNumber)

    /**
     * Returns the PID of the running embedded X11 subprocess if alive.
     */
    fun activeServerPid(): Long? {
        val proc = serverProcess ?: return null
        if (!proc.isAlive) return null
        return runCatching {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(proc) as? Number)?.toLong()
        }.getOrNull()
    }

    /**
     * Actively polls `${sharedTmpDir}/.X11-unix/X<displayNumber>` until it exists and accepts a
     * Unix domain socket connection (or process exits / timeout expires).
     */
    fun awaitX11SocketReady(
        sharedTmpDir: File,
        displayNumber: Int = 0,
        timeoutMs: Long = 10_000L,
        pollIntervalMs: Long = 150L,
        isProcessAlive: () -> Boolean = { serverProcess?.isAlive == true },
        socketProbe: (File) -> Boolean = { file -> probeUnixSocket(file) }
    ): Boolean {
        val socketFile = File(sharedTmpDir, ".X11-unix/X$displayNumber")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isProcessAlive()) return false
            if (socketFile.exists() && socketProbe(socketFile)) {
                _state.update { current ->
                    current.copy(
                        x11SocketReady = true,
                        x11SocketPath = socketFile.absolutePath,
                        connectionPhase = if (current.connected) {
                            X11ConnectionPhase.CONNECTED
                        } else {
                            X11ConnectionPhase.CONNECTING
                        },
                        lastStatusMessage = "Display :$displayNumber socket ready (${socketFile.absolutePath})"
                    )
                }
                return true
            }
            try {
                Thread.sleep(pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        _state.update {
            it.copy(
                x11SocketReady = false,
                x11SocketPath = socketFile.absolutePath,
                connectionPhase = X11ConnectionPhase.ERROR,
                lastStatusMessage = "Display :$displayNumber socket timed out after ${timeoutMs}ms"
            )
        }
        return false
    }

    /**
     * Starts `CmdEntryPoint` in a dedicated subprocess after cleaning stale Display `:0` locks,
     * running pre-flight binary/library checks, and setting explicit `LD_LIBRARY_PATH`, `TMPDIR`,
     * `XDG_RUNTIME_DIR`, `DISPLAY`, and `FEDORAFLOW_NATIVE_LIB_DIR`. Never throws.
     */
    fun startEmbeddedServerSubprocess(
        context: Context,
        launchConfig: DisplayLaunchConfig,
        sharedTmpDir: File,
        xkbConfigRoot: File,
        runtimeLibDir: File? = null,
        cleanLocksFirst: Boolean = true,
        onOutputLine: (String) -> Unit = {},
        onExit: (Int) -> Unit = {}
    ): Boolean {
        stopEmbeddedServer(sharedTmpDir = sharedTmpDir, cleanLocks = false)

        if (cleanLocksFirst) {
            val removed = cleanStaleLocksAndSockets(sharedTmpDir, displayNumber = 0)
            if (removed.isNotEmpty()) {
                onOutputLine("[x11-host] Cleaned stale X11 locks/sockets: ${removed.joinToString(", ")}")
            }
        }

        val preflight = runPreflightCheck(context, sharedTmpDir, xkbConfigRoot)
        preflight.diagnosticLines.forEach { onOutputLine("[x11-host] $it") }
        if (!preflight.ok) {
            val msg = "X11 pre-flight failed — missing: ${preflight.missingItems.joinToString(", ")}"
            _state.update {
                it.copy(
                    serverRunning = false,
                    connected = false,
                    x11SocketReady = false,
                    preflightOk = false,
                    connectionPhase = X11ConnectionPhase.ERROR,
                    lastStatusMessage = msg
                )
            }
            onOutputLine("[x11-host] ERROR: $msg")
            return false
        }

        runCatching { Os.chmod(sharedTmpDir.absolutePath, 0x3FF) }
        runCatching { Os.chmod(File(sharedTmpDir, ".X11-unix").absolutePath, 0x3FF) }

        val socketPath = File(sharedTmpDir, ".X11-unix/X0").absolutePath
        val spec = buildServerLaunchCommand(context, launchConfig, sharedTmpDir, xkbConfigRoot, runtimeLibDir)
        onOutputLine("[x11-host] Starting embedded X11 (${launchConfig.effectiveStack.displayName}) TMPDIR=${spec.sharedTmpDir}")
        _state.update {
            it.copy(
                preflightOk = true,
                x11SocketReady = false,
                x11SocketPath = socketPath,
                lastExitCode = null,
                connectionPhase = X11ConnectionPhase.STARTING_X11,
                lastStatusMessage = "Starting embedded X11 (${launchConfig.effectiveStack.displayName})…"
            )
        }

        return try {
            val pb = ProcessBuilder(spec.command).apply {
                directory(sharedTmpDir)
                redirectErrorStream(true)
                environment().putAll(spec.envVars)
            }
            val proc = pb.start()
            serverProcess = proc
            _state.update {
                it.copy(
                    serverRunning = true,
                    connectionPhase = X11ConnectionPhase.STARTING_X11,
                    lastStatusMessage = "Embedded X11 started; waiting for :0 socket"
                )
            }
            thread(name = "fedoraflow-xlorie-io", isDaemon = true) {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                        lines.forEach { onOutputLine("[x11] $it") }
                    }
                }
                val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
                if (serverProcess === proc) {
                    serverProcess = null
                }
                _state.update {
                    it.copy(
                        serverRunning = false,
                        connected = false,
                        x11SocketReady = false,
                        lastExitCode = exitCode,
                        connectionPhase = if (exitCode == 0) X11ConnectionPhase.STANDBY else X11ConnectionPhase.ERROR,
                        lastStatusMessage = if (exitCode == 0) {
                            "X11 server stopped"
                        } else {
                            "X11 server exited abnormally (code/signal $exitCode)"
                        }
                    )
                }
                onExit(exitCode)
            }
            true
        } catch (t: Throwable) {
            val msg = "Failed to launch CmdEntryPoint subprocess: ${t.message ?: t::class.java.simpleName}"
            Log.e(TAG, msg, t)
            _state.update {
                it.copy(
                    serverRunning = false,
                    connected = false,
                    x11SocketReady = false,
                    connectionPhase = X11ConnectionPhase.ERROR,
                    lastStatusMessage = msg
                )
            }
            onOutputLine("[x11-host] ERROR: $msg")
            false
        }
    }

    /**
     * Starts `libXlorie.so` / [CmdEntryPoint] inside the current process **only** when
     * [isolatedProcessConfirmed] is `true` (e.g., inside a dedicated `:x11` service process).
     */
    fun startInProcessCmdEntryPoint(
        launchConfig: DisplayLaunchConfig,
        sharedTmpDir: File,
        xkbConfigRoot: File,
        isolatedProcessConfirmed: Boolean = false
    ): Boolean {
        if (!isolatedProcessConfirmed) {
            _state.update {
                it.copy(
                    lastStatusMessage = "Refused in-process CmdEntryPoint launch in main UI process; use startEmbeddedServerSubprocess()"
                )
            }
            return false
        }
        if (!ensureDirectory(sharedTmpDir) || !xkbConfigRoot.canRead()) {
            return false
        }
        return try {
            Os.setenv("TMPDIR", sharedTmpDir.absolutePath, true)
            Os.setenv("XDG_RUNTIME_DIR", sharedTmpDir.absolutePath, true)
            Os.setenv("XKB_CONFIG_ROOT", xkbConfigRoot.absolutePath, true)
            for ((k, v) in launchConfig.envVars) {
                Os.setenv(k, v, true)
            }
            System.loadLibrary("Xlorie")
            val ctor = CmdEntryPoint::class.java.getDeclaredConstructor(Array<String>::class.java)
            ctor.isAccessible = true
            val entry = ctor.newInstance(launchConfig.x11Args.toTypedArray() as Any) as CmdEntryPoint
            _state.update {
                it.copy(
                    serverRunning = true,
                    connectionPhase = X11ConnectionPhase.STARTING_X11,
                    lastStatusMessage = "In-process CmdEntryPoint started (${entry.javaClass.simpleName})"
                )
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "In-process CmdEntryPoint launch failed safely", t)
            _state.update {
                it.copy(
                    serverRunning = false,
                    connectionPhase = X11ConnectionPhase.ERROR,
                    lastStatusMessage = "In-process X11 start failed: ${t.message ?: t::class.java.simpleName}"
                )
            }
            false
        }
    }

    /**
     * Terminates the running embedded X11 subprocess cleanly (SIGTERM -> wait -> SIGKILL) so no
     * zombie processes survive, and optionally removes stale Display `:0` locks and sockets.
     */
    fun stopEmbeddedServer(sharedTmpDir: File? = null, cleanLocks: Boolean = true) {
        val proc = serverProcess
        serverProcess = null
        if (proc != null) {
            runCatching {
                proc.destroy()
                if (!proc.waitFor(800L, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(500L, TimeUnit.MILLISECONDS)
                }
            }
        }
        if (cleanLocks && sharedTmpDir != null) {
            cleanStaleLocksAndSockets(sharedTmpDir, displayNumber = 0)
        }
        _state.update {
            it.copy(
                serverRunning = false,
                connected = false,
                x11SocketReady = false,
                connectionPhase = X11ConnectionPhase.STANDBY,
                lastStatusMessage = "X11 server stopped"
            )
        }
    }

    companion object {
        private const val TAG = "X11DisplayBridge"
        val REFRESH_RATE_PRESETS: List<Float> = listOf(60f, 90f, 120f, 144f)

        /**
         * Deletes stale Display locks and sockets (`.X0-lock` and `.X11-unix/X0`).
         */
        fun cleanStaleLocksAndSocketsStatic(sharedTmpDir: File, displayNumber: Int = 0): List<String> {
            val removed = mutableListOf<String>()
            val candidates = listOf(
                File(sharedTmpDir, ".X$displayNumber-lock"),
                File(sharedTmpDir, ".X11-unix/X$displayNumber")
            )
            for (file in candidates) {
                if (file.exists()) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        removed += file.name
                    }
                }
            }
            return removed
        }

        private fun probeUnixSocket(socketFile: File): Boolean = runCatching {
            LocalSocket().use { socket ->
                socket.connect(
                    LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)
                )
                true
            }
        }.getOrDefault(false)

        /**
         * Creates an explicit [Intent] targeting vendored `:lorie`'s `com.termux.x11.MainActivity`.
         */
        fun createLorieActivityIntent(context: Context, documentTag: String? = null): Intent =
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!documentTag.isNullOrBlank()) {
                    data = Uri.parse("termux-x11-window://$documentTag")
                }
            }

        /**
         * Computes CVT-aligned X11 desktop dimensions matching `LorieView.setCvtDimensions`
         * (8-pixel horizontal rounding and the standard 1366x768 exception), supporting 16:10
         * tablets and portrait phones cleanly.
         */
        fun computeScaledDimensions(
            physicalWidthPx: Int,
            physicalHeightPx: Int,
            scalePercent: Int = 100,
            adjustForOrientation: Boolean = true
        ): Pair<Int, Int> {
            val safeW = physicalWidthPx.coerceAtLeast(8)
            val safeH = physicalHeightPx.coerceAtLeast(8)
            val safeScale = scalePercent.coerceIn(30, 300)
            var w = (safeW * 100f / safeScale).roundToInt().coerceAtLeast(8)
            var h = (safeH * 100f / safeScale).roundToInt().coerceAtLeast(8)

            if (adjustForOrientation && ((safeW < safeH && w > h) || (safeW > safeH && w < h))) {
                val tmp = w
                w = h
                h = tmp
            }

            val rounded = (w - (w % 8)).coerceAtLeast(8)
            val cvtW = if (rounded == 1360 && h == 768) 1366 else rounded
            return cvtW to h
        }

        /**
         * Picks the closest supported refresh rate <= requestedHz (or nearest supported rate if
         * all rates exceed requestedHz).
         */
        fun selectBestSupportedRefreshRate(
            requestedHz: Float,
            supportedRates: List<Float>
        ): Float {
            val valid = supportedRates.filter { it > 0f }
            if (valid.isEmpty()) return requestedHz.coerceIn(60f, 144f)
            return valid.minByOrNull { abs(it - requestedHz) } ?: 60f
        }

        /**
         * Formats an aspect ratio label such as `"16:10"` or `"9:19.5"` for display telemetry.
         */
        fun formatAspectRatio(width: Int, height: Int): String {
            if (width <= 0 || height <= 0) return "—"
            val divisor = gcd(width, height)
            val rw = width / divisor
            val rh = height / divisor
            return when {
                rw == 8 && rh == 5 -> "16:10"
                rw == 5 && rh == 8 -> "10:16"
                rw <= 32 && rh <= 32 -> "$rw:$rh"
                else -> {
                    val normalized = width.toFloat() / height.toFloat()
                    if (normalized >= 1f) {
                        val x10 = (normalized * 10f).roundToInt() / 10f
                        "${trimDecimal(x10)}:1"
                    } else {
                        val y10 = ((1f / normalized) * 10f).roundToInt() / 10f
                        "1:${trimDecimal(y10)}"
                    }
                }
            }
        }

        private fun gcd(a: Int, b: Int): Int {
            var x = abs(a)
            var y = abs(b)
            while (y != 0) {
                val tmp = x % y
                x = y
                y = tmp
            }
            return x.coerceAtLeast(1)
        }

        private fun trimDecimal(value: Float): String {
            val asInt = value.toInt()
            return if (abs(value - asInt) < 0.05f) asInt.toString() else value.toString()
        }

        private fun axisToDirection(value: Float): Int = when {
            value < -0.5f -> -1
            value > 0.5f -> 1
            else -> 0
        }

        private fun ensureDirectory(dir: File): Boolean =
            (dir.isDirectory && dir.canWrite()) || dir.mkdirs()

        internal fun collectChildSurfaceViews(root: ViewGroup): List<SurfaceView> {
            val result = ArrayList<SurfaceView>()
            for (i in 0 until root.childCount) {
                when (val child = root.getChildAt(i)) {
                    is SurfaceView -> result += child
                    is ViewGroup -> result += collectChildSurfaceViews(child)
                }
            }
            return result
        }
    }
}
