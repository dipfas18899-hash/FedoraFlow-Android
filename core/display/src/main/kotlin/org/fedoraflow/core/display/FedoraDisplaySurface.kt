package org.fedoraflow.core.display

import android.annotation.SuppressLint
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.x11.LorieView
import com.termux.x11.MainActivity
import com.termux.x11.input.InputEventSender
import com.termux.x11.input.TouchInputHandler
import kotlinx.coroutines.delay
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.GpuStack

/**
 * Full-bleed Jetpack Compose host wrapping vendored `:lorie`'s [LorieView] inside [AndroidView].
 *
 * Features:
 * - Forwards touch-to-mouse gestures ([TouchInputHandler]), hardware keyboard, mouse, stylus,
 *   and gamepad (`SOURCE_GAMEPAD`, `SOURCE_JOYSTICK`) events.
 * - Attaches `SurfaceHolder.Callback` listeners to internal `SurfaceView`s to apply 60/90/120/144 Hz
 *   `Surface.setFrameRate` hints on API 30+.
 * - Safely guards against [LorieView]'s upstream requirement for a `com.termux.x11.MainActivity`
 *   context: when composed inside a standard `ComponentActivity`, renders a non-crashing
 *   placeholder `SurfaceView` with a clear translucent host banner and optional launch action.
 * - Shows a crisp translucent status/fallback banner only while waiting for X11 connection or
 *   when [RendererWatchdog] has switched to `llvmpipe` fallback (`BridgeHealth.DEGRADED`).
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun FedoraDisplaySurface(
    bridge: X11DisplayBridge,
    modifier: Modifier = Modifier,
    watchdogState: WatchdogState? = null,
    touchInputHandler: TouchInputHandler? = null,
    onRetryGpu: (() -> Unit)? = null,
    onLaunchLorieHost: (() -> Unit)? = null,
    onSurfaceReady: ((Surface, Int, Int) -> Unit)? = null,
    onSurfaceDestroyed: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val bridgeState by bridge.state.collectAsState()
    val mainActivity = remember(context) { MainActivity.findActivity(context) }

    // Keep connection state fresh without busy-looping.
    LaunchedEffect(bridge, bridgeState.attachedToLorieView) {
        while (true) {
            val connected = bridge.refreshConnectionState()
            delay(if (connected) 1_500L else 500L)
        }
    }

    // Track display refresh rates whenever the host attaches.
    LaunchedEffect(mainActivity, bridge) {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { context.display }.getOrNull()
        } else {
            null
        }
        val supported = display?.supportedModes?.map { it.refreshRate } ?: emptyList()
        if (supported.isNotEmpty()) {
            bridge.updateSupportedRefreshRates(supported)
        }
    }

    LaunchedEffect(bridge, bridgeState.targetRefreshRateHz, bridgeState.surfaceReady) {
        if (bridgeState.surfaceReady && mainActivity != null) {
            bridge.applyFrameRateToAttachedLorieView(bridgeState.targetRefreshRateHz)
        }
    }

    DisposableEffect(bridge) {
        onDispose {
            bridge.detach()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E17))
    ) {
        if (mainActivity != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val lorieView = LorieView(ctx, null).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        isFocusable = true
                        isFocusableInTouchMode = true
                    }

                    val activeTouchHandler = touchInputHandler
                        ?: runCatching {
                            TouchInputHandler(mainActivity, InputEventSender(mainActivity, lorieView))
                        }.getOrNull()

                    lorieView.setCallback { screenWidth, screenHeight, inputTransform ->
                        activeTouchHandler?.handleInputTransformChanged(
                            screenWidth,
                            screenHeight,
                            inputTransform
                        )
                        bridge.onViewportChanged(screenWidth, screenHeight, surfaceReady = true)
                    }

                    lorieView.setOnTouchListener { v, event ->
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
                            event.actionMasked == MotionEvent.ACTION_DOWN
                        ) {
                            v.requestUnbufferedDispatch(event)
                        }
                        when {
                            event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
                                event.isFromSource(InputDevice.SOURCE_JOYSTICK) ->
                                activeTouchHandler?.handleTouchEvent(v, lorieView, event) == true ||
                                    bridge.handleGenericMotionEvent(event)
                            activeTouchHandler != null ->
                                activeTouchHandler.handleTouchEvent(v, lorieView, event)
                            else -> false
                        }
                    }

                    lorieView.setOnHoverListener { v, event ->
                        activeTouchHandler?.handleTouchEvent(v, lorieView, event) ?: false
                    }

                    lorieView.setOnGenericMotionListener { v, event ->
                        val handledByLorie = activeTouchHandler?.handleTouchEvent(v, lorieView, event)
                            ?: false
                        if (handledByLorie) {
                            true
                        } else {
                            bridge.handleGenericMotionEvent(event)
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        lorieView.setOnCapturedPointerListener { v, event ->
                            activeTouchHandler?.handleTouchEvent(v, lorieView, event) ?: false
                        }
                    }

                    lorieView.setOnKeyListener { _, _, event ->
                        val handled = activeTouchHandler?.sendKeyEvent(event) ?: false
                        if (handled) true else bridge.handleKeyEvent(event)
                    }

                    attachSurfaceCallbacks(
                        surfaces = X11DisplayBridge.collectChildSurfaceViews(lorieView),
                        bridge = bridge,
                        onSurfaceReady = onSurfaceReady,
                        onSurfaceDestroyed = onSurfaceDestroyed
                    )

                    bridge.attach(
                        view = lorieView,
                        prefs = mainActivity.prefs,
                        touchInputHandler = activeTouchHandler
                    )
                    lorieView
                },
                update = { lorieView ->
                    if (lorieView.measuredWidth > 0 && lorieView.measuredHeight > 0 && !bridgeState.surfaceReady) {
                        bridge.onViewportChanged(lorieView.measuredWidth, lorieView.measuredHeight)
                    }
                }
            )
        } else {
            // Safe fallback SurfaceView when hosted inside a Compose ComponentActivity rather than
            // com.termux.x11.MainActivity (prevents upstream LorieView NPE on activity.prefs).
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        isFocusable = true
                        isFocusableInTouchMode = true
                        holder.addCallback(
                            createSurfaceCallback(
                                bridge = bridge,
                                onSurfaceReady = onSurfaceReady,
                                onSurfaceDestroyed = onSurfaceDestroyed
                            )
                        )
                        setOnKeyListener { _, _, event -> bridge.handleKeyEvent(event) }
                        setOnGenericMotionListener { _, event -> bridge.handleGenericMotionEvent(event) }
                    }
                },
                update = { surfaceView ->
                    if (bridgeState.appliedRefreshRateHz != bridgeState.targetRefreshRateHz) {
                        bridge.applyFrameRate(surfaceView.holder.surface, bridgeState.targetRefreshRateHz)
                    }
                }
            )
        }

        val showFallbackBanner = watchdogState != null &&
            (watchdogState.fallbackActive ||
                watchdogState.health == BridgeHealth.DEGRADED ||
                (watchdogState.activeStack == GpuStack.LLVMPIPE &&
                    watchdogState.requestedStack != GpuStack.LLVMPIPE))

        val showConnectionBanner = !bridgeState.connected

        // Top translucent software-fallback alert (only shown when degraded/fallback is active).
        AnimatedVisibility(
            visible = showFallbackBanner,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 16.dp, start = 16.dp, end = 16.dp)
        ) {
            watchdogState?.let { ws ->
                FallbackOverlayBanner(
                    watchdogState = ws,
                    onRetryGpu = onRetryGpu
                )
            }
        }

        // Centered translucent waiting banner (hidden automatically once X11 connects).
        AnimatedVisibility(
            visible = showConnectionBanner,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
        ) {
            ConnectionWaitingBanner(
                phase = bridgeState.connectionPhase,
                statusMessage = bridgeState.lastStatusMessage,
                needsLorieActivityHost = mainActivity == null,
                onLaunchLorieHost = onLaunchLorieHost
            )
        }
    }
}

private fun attachSurfaceCallbacks(
    surfaces: List<SurfaceView>,
    bridge: X11DisplayBridge,
    onSurfaceReady: ((Surface, Int, Int) -> Unit)?,
    onSurfaceDestroyed: (() -> Unit)?
) {
    surfaces.forEachIndexed { index, surfaceView ->
        // Attach full viewport reporting to the primary picture surface (index 0) and still apply
        // refresh-rate hints to auxiliary cursor overlays.
        val callback = if (index == 0) {
            createSurfaceCallback(bridge, onSurfaceReady, onSurfaceDestroyed)
        } else {
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    bridge.applyFrameRate(holder.surface, bridge.state.value.targetRefreshRateHz)
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            }
        }
        surfaceView.holder.addCallback(callback)
    }
}

private fun createSurfaceCallback(
    bridge: X11DisplayBridge,
    onSurfaceReady: ((Surface, Int, Int) -> Unit)?,
    onSurfaceDestroyed: (() -> Unit)?
): SurfaceHolder.Callback = object : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) {
        bridge.applyFrameRate(holder.surface, bridge.state.value.targetRefreshRateHz)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        bridge.applyFrameRate(holder.surface, bridge.state.value.targetRefreshRateHz)
        bridge.onViewportChanged(width, height, surfaceReady = true)
        onSurfaceReady?.invoke(holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        bridge.onSurfaceDestroyed()
        onSurfaceDestroyed?.invoke()
    }
}

@Composable
private fun ConnectionWaitingBanner(
    phase: X11ConnectionPhase,
    statusMessage: String,
    needsLorieActivityHost: Boolean,
    onLaunchLorieHost: (() -> Unit)?
) {
    val accent = when (phase) {
        X11ConnectionPhase.ERROR -> Color(0xFFF87171)
        X11ConnectionPhase.CONNECTED -> Color(0xFF34D399)
        X11ConnectionPhase.CONNECTING -> Color(0xFF38BDF8)
        X11ConnectionPhase.STARTING_X11 -> Color(0xFF60A5FA)
        X11ConnectionPhase.STANDBY -> Color(0xFF93C5FD)
    }
    ComposeSurface(
        modifier = Modifier.widthIn(max = 420.dp),
        shape = RoundedCornerShape(20.dp),
        color = Color(0xCC111827),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (phase == X11ConnectionPhase.STARTING_X11 || phase == X11ConnectionPhase.CONNECTING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = accent
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(accent, CircleShape)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = when {
                        phase == X11ConnectionPhase.ERROR -> "X11 Host Error"
                        phase == X11ConnectionPhase.STARTING_X11 -> "Starting embedded X11 (:0)…"
                        phase == X11ConnectionPhase.CONNECTING -> "Connecting to Display :0…"
                        needsLorieActivityHost -> "X11 Host: ${phase.label}"
                        else -> "Waiting for X11 desktop"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFF8FAFC)
                )
            }
            Text(
                text = if (needsLorieActivityHost && phase == X11ConnectionPhase.STANDBY) {
                    "Embedded X11 service is starting automatically. Open the Display Host to render Fedora."
                } else {
                    statusMessage
                },
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xCCCBD5E1)
            )
            if (needsLorieActivityHost && onLaunchLorieHost != null) {
                TextButton(
                    onClick = onLaunchLorieHost,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF93C5FD))
                ) {
                    Text("Open X11 Display Host")
                }
            }
        }
    }
}

@Composable
private fun FallbackOverlayBanner(
    watchdogState: WatchdogState,
    onRetryGpu: (() -> Unit)?
) {
    ComposeSurface(
        modifier = Modifier.widthIn(max = 520.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xD91F1B10),
        border = BorderStroke(1.dp, Color(0x66F59E0B))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(Color(0xFFF59E0B), CircleShape)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Software Rendering Fallback (llvmpipe)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFFDE68A)
                )
                Text(
                    text = watchdogState.diagnosticMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xE6FEF3C7),
                    maxLines = 2
                )
            }
            if (onRetryGpu != null) {
                TextButton(
                    onClick = onRetryGpu,
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFBBF24))
                ) {
                    Text("Retry GPU")
                }
            }
        }
    }
}
