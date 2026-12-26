package org.fedoraflow.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.fedoraflow.app.ai.AiRepairStatus
import org.fedoraflow.app.ui.FedoraFlowUiState
import org.fedoraflow.app.ui.theme.FedoraColors
import org.fedoraflow.app.ui.theme.GlassSurfaceBox
import org.fedoraflow.app.ui.theme.StatusPill
import org.fedoraflow.app.ui.theme.healthColor
import org.fedoraflow.core.display.DisplayTouchMode
import org.fedoraflow.core.display.FedoraDisplaySurface
import org.fedoraflow.core.display.StickyModifier
import org.fedoraflow.core.display.X11ConnectionPhase
import org.fedoraflow.core.display.X11DisplayBridge
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkspaceScreen(
    state: FedoraFlowUiState,
    displayBridge: X11DisplayBridge,
    autoHealEnabled: Boolean,
    repairStatus: AiRepairStatus,
    onToggleAutoHeal: (Boolean) -> Unit,
    onOpenAiDrawer: () -> Unit,
    onDismissRepairCard: () -> Unit,
    onRestartX11: () -> Unit,
    onOpenNativeHost: () -> Unit,
    onRetryGpu: () -> Unit,
    onReconnectMedia: () -> Unit,
    onToggleCameraLens: () -> Unit,
    onUpdateScaling: (Int) -> Unit,
    onSetTouchMode: (DisplayTouchMode) -> Unit,
    onShutdown: () -> Unit,
    onExitWorkspace: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var toolbarExpanded by rememberSaveable { mutableStateOf(true) }
    var immersiveBarsHidden by rememberSaveable { mutableStateOf(true) }
    var showShutdownDialog by rememberSaveable { mutableStateOf(false) }

    val activity = remember(context) { context.findActivity() }
    DisposableEffect(activity, immersiveBarsHidden) {
        val window = activity?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersiveBarsHidden) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            val w = activity?.window
            if (w != null) {
                val controller = WindowCompat.getInsetsController(w, w.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.isAppearanceLightStatusBars = false
                controller.isAppearanceLightNavigationBars = false
            }
        }
    }

    val safePadding = WindowInsets.safeDrawing.asPaddingValues()
    val display = state.displayState
    val gpuDotColor = healthColor(state.watchdogState.health)
    val panelW = state.deviceProfile?.display?.widthPx ?: 1920
    val panelH = state.deviceProfile?.display?.heightPx ?: 1200
    val (scaledW, scaledH) = X11DisplayBridge.computeScaledDimensions(
        physicalWidthPx = panelW,
        physicalHeightPx = panelH,
        scalePercent = display.displayScalePercent
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FedoraColors.Background)
    ) {
        // Full-bleed embedded display host
        FedoraDisplaySurface(
            bridge = displayBridge,
            watchdogState = state.watchdogState,
            onRetryGpu = onRetryGpu,
            onLaunchLorieHost = onOpenNativeHost,
            modifier = Modifier.fillMaxSize()
        )

        // Top-right Auto-Heal AI toggle + AI Drawer trigger + collapsible repair status card
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(safePadding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                GlassSurfaceBox(
                    shape = CircleShape,
                    borderTint = if (autoHealEnabled) FedoraColors.Healthy else FedoraColors.Neutral,
                    fillColor = Color(0xD80A1220),
                    modifier = Modifier.clickable { onToggleAutoHeal(!autoHealEnabled) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(
                                    if (autoHealEnabled) FedoraColors.Healthy else FedoraColors.Neutral,
                                    CircleShape
                                )
                        )
                        Text(
                            text = if (autoHealEnabled) "Auto-Heal AI: ON" else "Auto-Heal AI: OFF",
                            style = MaterialTheme.typography.labelSmall,
                            color = FedoraColors.TextPrimary
                        )
                    }
                }
                GlassSurfaceBox(
                    shape = CircleShape,
                    borderTint = if (repairStatus.active) FedoraColors.Secondary else FedoraColors.PrimaryBright,
                    fillColor = Color(0xE010203E),
                    modifier = Modifier.clickable(onClick = onOpenAiDrawer)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = "Open AI Supervisor Drawer",
                            tint = FedoraColors.Secondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "AI",
                            style = MaterialTheme.typography.labelSmall,
                            color = FedoraColors.TextPrimary
                        )
                    }
                }
            }
            AiRepairStatusCard(
                status = repairStatus,
                onOpenAiDrawer = onOpenAiDrawer,
                onDismiss = onDismissRepairCard,
                modifier = Modifier.widthIn(max = 400.dp)
            )
        }

        // Top-left minimal return + native X11 host pill when toolbar is minimized
        AnimatedVisibility(
            visible = !toolbarExpanded,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(safePadding)
                .padding(16.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!display.attachedToLorieView) {
                    GlassSurfaceBox(
                        shape = CircleShape,
                        borderTint = FedoraColors.PrimaryBright,
                        fillColor = Color(0xE010203E),
                        modifier = Modifier.clickable(onClick = onOpenNativeHost)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = "Open Native X11 Host",
                                tint = FedoraColors.Secondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Open Native X11 Host",
                                style = MaterialTheme.typography.labelMedium,
                                color = FedoraColors.TextPrimary
                            )
                        }
                    }
                }
                GlassSurfaceBox(
                    shape = CircleShape,
                    borderTint = gpuDotColor,
                    modifier = Modifier.clickable { toolbarExpanded = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(gpuDotColor, CircleShape)
                        )
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "Expand workspace controls",
                            tint = FedoraColors.TextPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Controls",
                            style = MaterialTheme.typography.labelMedium,
                            color = FedoraColors.TextPrimary
                        )
                    }
                }
            }
        }

        // Expanded collapsible floating translucent toolbar
        AnimatedVisibility(
            visible = toolbarExpanded,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut() + scaleOut(targetScale = 0.94f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(safePadding)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            GlassSurfaceBox(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth(),
                shape = RoundedCornerShape(28.dp),
                fillColor = Color(0xE00A101E)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Header row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            IconButton(
                                onClick = onExitWorkspace,
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(FedoraColors.SurfaceVariant.copy(alpha = 0.7f))
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Back to dashboard",
                                    tint = FedoraColors.TextPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = "FedoraFlow X11 Workspace",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "${scaledW}×${scaledH} · ${display.targetRefreshRateHz.toInt()} Hz · ${display.touchMode.label}",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFeatureSettings = "tnum"
                                    ),
                                    color = FedoraColors.TextMuted
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val (phaseLabel, phaseColor) = when (display.connectionPhase) {
                                X11ConnectionPhase.CONNECTED -> "X11 Live" to FedoraColors.Healthy
                                X11ConnectionPhase.CONNECTING -> "Connecting" to FedoraColors.Secondary
                                X11ConnectionPhase.STARTING_X11 -> "Starting X11" to FedoraColors.Secondary
                                X11ConnectionPhase.ERROR -> "X11 Error" to FedoraColors.Error
                                X11ConnectionPhase.STANDBY -> "Standby" to FedoraColors.Neutral
                            }
                            StatusPill(
                                label = phaseLabel,
                                color = phaseColor
                            )
                            IconButton(
                                onClick = { toolbarExpanded = false },
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(FedoraColors.SurfaceVariant.copy(alpha = 0.7f))
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Minimize toolbar",
                                    tint = FedoraColors.TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // Prominent Open Native X11 Host button (launches embedded com.termux.x11.MainActivity)
                    Button(
                        onClick = onOpenNativeHost,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FedoraColors.Primary,
                            contentColor = FedoraColors.OnPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DesktopWindows,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Open Native X11 Host",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    // Input controls: keyboard + pointer mode + restart X11
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = false,
                            onClick = { displayBridge.toggleKeyboardVisible() },
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Keyboard,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Keyboard", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.7f),
                                labelColor = FedoraColors.TextPrimary,
                                iconColor = FedoraColors.Secondary
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = false,
                                borderColor = Color(0x309DC2FF)
                            )
                        )

                        FilterChip(
                            selected = false,
                            onClick = onRestartX11,
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.RestartAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Restart X11", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.7f),
                                labelColor = FedoraColors.TextPrimary,
                                iconColor = FedoraColors.PrimaryBright
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = false,
                                borderColor = Color(0x309DC2FF)
                            )
                        )

                        FilterChip(
                            selected = display.touchMode == DisplayTouchMode.SIMULATED_TOUCH,
                            onClick = { onSetTouchMode(DisplayTouchMode.SIMULATED_TOUCH) },
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.TouchApp,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Touch-First", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                                selectedContainerColor = FedoraColors.PrimaryContainer,
                                labelColor = FedoraColors.TextSecondary,
                                selectedLabelColor = FedoraColors.Secondary
                            )
                        )

                        FilterChip(
                            selected = display.touchMode == DisplayTouchMode.TRACKPAD,
                            onClick = { onSetTouchMode(DisplayTouchMode.TRACKPAD) },
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Mouse,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Trackpad", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                                selectedContainerColor = FedoraColors.PrimaryContainer,
                                labelColor = FedoraColors.TextSecondary,
                                selectedLabelColor = FedoraColors.Secondary
                            )
                        )

                        FilterChip(
                            selected = display.touchMode == DisplayTouchMode.DIRECT_TOUCH,
                            onClick = { onSetTouchMode(DisplayTouchMode.DIRECT_TOUCH) },
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.TouchApp,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Direct Touch", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                                selectedContainerColor = FedoraColors.PrimaryContainer,
                                labelColor = FedoraColors.TextSecondary,
                                selectedLabelColor = FedoraColors.Secondary
                            )
                        )

                        FilterChip(
                            selected = state.cameraFrontFacing,
                            onClick = onToggleCameraLens,
                            shape = CircleShape,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Cameraswitch,
                                    contentDescription = "Flip camera",
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = if (state.cameraFrontFacing) "Cam: Front" else "Cam: Rear",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                                selectedContainerColor = FedoraColors.PrimaryContainer,
                                labelColor = FedoraColors.TextSecondary,
                                selectedLabelColor = FedoraColors.Secondary
                            )
                        )
                    }

                    // Sticky modifiers + Tab/Esc
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            StickyModifier.CTRL,
                            StickyModifier.ALT,
                            StickyModifier.SUPER
                        ).forEach { modifierKey ->
                            val active = modifierKey in display.stickyModifiers
                            FilterChip(
                                selected = active,
                                onClick = { displayBridge.toggleStickyModifier(modifierKey) },
                                shape = RoundedCornerShape(12.dp),
                                label = {
                                    Text(
                                        text = modifierKey.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                                    selectedContainerColor = FedoraColors.Secondary,
                                    labelColor = FedoraColors.TextPrimary,
                                    selectedLabelColor = FedoraColors.OnSecondary
                                )
                            )
                        }
                        ActionKeyChip(label = "Tab", onClick = { displayBridge.sendTab() })
                        ActionKeyChip(label = "Esc", onClick = { displayBridge.sendEscape() })
                    }

                    // Resolution / DPI scaling slider
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Resolution / DPI Scaling",
                                style = MaterialTheme.typography.labelMedium,
                                color = FedoraColors.TextSecondary
                            )
                            Text(
                                text = "${display.displayScalePercent}% (${scaledW}×${scaledH})",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFeatureSettings = "tnum"
                                ),
                                color = FedoraColors.Secondary
                            )
                        }
                        Slider(
                            value = display.displayScalePercent.coerceIn(50, 200).toFloat(),
                            onValueChange = { raw ->
                                val snapped = ((raw / 10f).roundToInt() * 10).coerceIn(50, 200)
                                onUpdateScaling(snapped)
                            },
                            valueRange = 50f..200f,
                            steps = 14,
                            colors = SliderDefaults.colors(
                                thumbColor = FedoraColors.Secondary,
                                activeTrackColor = FedoraColors.PrimaryBright,
                                inactiveTrackColor = FedoraColors.SurfaceVariant
                            )
                        )
                    }

                    // Bottom utilities row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = onReconnectMedia,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, FedoraColors.GlassBorderStart),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = FedoraColors.TextPrimary),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Sync,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = FedoraColors.Secondary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Reconnect Audio/Cam",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1
                            )
                        }

                        IconButton(
                            onClick = { immersiveBarsHidden = !immersiveBarsHidden },
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(FedoraColors.SurfaceVariant.copy(alpha = 0.7f))
                                .border(1.dp, FedoraColors.GlassBorderStart, CircleShape)
                        ) {
                            Icon(
                                imageVector = if (immersiveBarsHidden) {
                                    Icons.Rounded.FullscreenExit
                                } else {
                                    Icons.Rounded.Fullscreen
                                },
                                contentDescription = "Toggle Android system bars",
                                tint = FedoraColors.TextPrimary
                            )
                        }

                        OutlinedButton(
                            onClick = { showShutdownDialog = true },
                            shape = CircleShape,
                            border = BorderStroke(1.dp, FedoraColors.Error.copy(alpha = 0.55f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = FedoraColors.Error),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = "Shutdown session",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Shutdown", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }

    if (showShutdownDialog) {
        AlertDialog(
            onDismissRequest = { showShutdownDialog = false },
            containerColor = FedoraColors.Surface,
            titleContentColor = FedoraColors.TextPrimary,
            textContentColor = FedoraColors.TextSecondary,
            title = { Text("Shut down Fedora session?") },
            text = {
                Text(
                    "This cleanly stops the running Fedora desktop, PulseAudio/Camera/D-Bus bridges, " +
                        "and the embedded X11 server. Installed apps and files remain preserved."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showShutdownDialog = false
                        onShutdown()
                        onExitWorkspace()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FedoraColors.Error,
                        contentColor = Color(0xFF28050D)
                    ),
                    shape = CircleShape
                ) {
                    Text("Shutdown")
                }
            },
            dismissButton = {
                TextButton(onClick = { showShutdownDialog = false }) {
                    Text("Cancel", color = FedoraColors.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun ActionKeyChip(
    label: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(FedoraColors.SurfaceVariant.copy(alpha = 0.85f))
            .border(1.dp, Color(0x389DC2FF), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = FedoraColors.TextPrimary
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
