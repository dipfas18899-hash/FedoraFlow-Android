package org.fedoraflow.app.ui.screens

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FolderShared
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fedoraflow.app.BuildConfig
import org.fedoraflow.app.ui.BridgeKind
import org.fedoraflow.app.ui.FedoraFlowUiState
import org.fedoraflow.app.ui.theme.AccentTag
import org.fedoraflow.app.ui.theme.FedoraColors
import org.fedoraflow.app.ui.theme.GlassCard
import org.fedoraflow.app.ui.theme.StatusPill
import org.fedoraflow.app.ui.theme.healthColor
import org.fedoraflow.app.ui.theme.healthLabel
import org.fedoraflow.app.updater.UpdateUiState
import org.fedoraflow.core.model.BridgeHealth
import org.fedoraflow.core.model.BridgeItemStatus
import org.fedoraflow.core.model.GpuStack

@Composable
fun TelemetryScreen(
    state: FedoraFlowUiState,
    updateState: UpdateUiState,
    isExpanded: Boolean,
    onToggleBridge: (BridgeKind, Boolean) -> Unit,
    onSelectGpuOverride: (GpuStack?) -> Unit,
    onRetryGpu: () -> Unit,
    onToggleCameraLens: () -> Unit,
    onCopyAdbCommand: () -> Unit,
    onRefreshHardware: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onCheckForUpdates: () -> Unit,
    modifier: Modifier = Modifier
) {
    val telemetry = state.bridgeTelemetry
    val allItems = listOf(
        telemetry.gpu,
        telemetry.audio,
        telemetry.camera,
        telemetry.notifications,
        telemetry.clipboard
    )
    val healthyCount = allItems.count { it.health == BridgeHealth.ACTIVE }
    val degradedCount = allItems.count { it.health == BridgeHealth.DEGRADED || it.health == BridgeHealth.ERROR }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isExpanded) 24.dp else 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Hardware Telemetry",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = "Live bridge status, GPU driver overrides & Signal 9 health",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            IconButton(
                onClick = onRefreshHardware,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(FedoraColors.SurfaceVariant.copy(alpha = 0.7f))
                    .border(1.dp, FedoraColors.GlassBorderStart, CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Refresh telemetry",
                    tint = FedoraColors.PrimaryBright
                )
            }
        }

        // Summary strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SummaryBadge(
                label = "Active",
                value = "$healthyCount/${allItems.size}",
                color = FedoraColors.Healthy,
                modifier = Modifier.weight(1f)
            )
            SummaryBadge(
                label = "Attention",
                value = degradedCount.toString(),
                color = if (degradedCount > 0) FedoraColors.Degraded else FedoraColors.Neutral,
                modifier = Modifier.weight(1f)
            )
            SummaryBadge(
                label = "GPU Stack",
                value = when (state.watchdogState.activeStack) {
                    GpuStack.TURNIP_ZINK -> "Turnip"
                    GpuStack.VIRGL_ANGLE -> "VirGL"
                    GpuStack.LLVMPIPE -> "LLVMpipe"
                },
                color = if (state.watchdogState.fallbackActive) FedoraColors.Degraded else FedoraColors.Secondary,
                modifier = Modifier.weight(1f)
            )
        }

        // GPU Acceleration card (full width for override chips)
        GpuBridgeCard(
            status = telemetry.gpu,
            state = state,
            onToggle = { onToggleBridge(BridgeKind.GPU, it) },
            onSelectOverride = onSelectGpuOverride,
            onRetryGpu = onRetryGpu
        )

        // Bridge toggle cards grid (2 columns on expanded tablets/landscape)
        if (isExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                AudioBridgeCard(
                    status = telemetry.audio,
                    state = state,
                    onToggle = { onToggleBridge(BridgeKind.AUDIO, it) },
                    modifier = Modifier.weight(1f)
                )
                CameraBridgeCard(
                    status = telemetry.camera,
                    state = state,
                    onToggle = { onToggleBridge(BridgeKind.CAMERA, it) },
                    onToggleLens = onToggleCameraLens,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                NotificationBridgeCard(
                    status = telemetry.notifications,
                    onToggle = { onToggleBridge(BridgeKind.NOTIFICATIONS, it) },
                    modifier = Modifier.weight(1f)
                )
                ClipboardStorageCard(
                    status = telemetry.clipboard,
                    state = state,
                    onToggle = { onToggleBridge(BridgeKind.CLIPBOARD, it) },
                    modifier = Modifier.weight(1f)
                )
            }
        } else {
            AudioBridgeCard(
                status = telemetry.audio,
                state = state,
                onToggle = { onToggleBridge(BridgeKind.AUDIO, it) }
            )
            CameraBridgeCard(
                status = telemetry.camera,
                state = state,
                onToggle = { onToggleBridge(BridgeKind.CAMERA, it) },
                onToggleLens = onToggleCameraLens
            )
            NotificationBridgeCard(
                status = telemetry.notifications,
                onToggle = { onToggleBridge(BridgeKind.NOTIFICATIONS, it) }
            )
            ClipboardStorageCard(
                status = telemetry.clipboard,
                state = state,
                onToggle = { onToggleBridge(BridgeKind.CLIPBOARD, it) }
            )
        }

        // Dedicated Phantom Process Killer (Signal 9) Health Card
        PhantomProcessHealthCard(
            state = state,
            onCopyAdbCommand = onCopyAdbCommand
        )

        // 24/7 Battery Exemption & In-App Self-Updater Card
        PersistenceAndUpdatesCard(
            isBatteryExempt = state.isBatteryOptimizationExempt,
            updateState = updateState,
            onRequestBatteryExemption = onRequestBatteryExemption,
            onCheckForUpdates = onCheckForUpdates
        )

        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun SummaryBadge(
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        borderTint = color.copy(alpha = 0.5f),
        contentPadding = 12.dp
    ) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = FedoraColors.TextMuted,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GpuBridgeCard(
    status: BridgeItemStatus,
    state: FedoraFlowUiState,
    onToggle: (Boolean) -> Unit,
    onSelectOverride: (GpuStack?) -> Unit,
    onRetryGpu: () -> Unit
) {
    val isDegraded = status.health == BridgeHealth.DEGRADED ||
        state.watchdogState.health == BridgeHealth.DEGRADED ||
        state.watchdogState.fallbackActive
    val tint = healthColor(status.health)

    GlassCard(
        shape = RoundedCornerShape(26.dp),
        borderTint = tint,
        contentPadding = 18.dp
    ) {
        BridgeCardHeader(
            icon = Icons.Rounded.AutoAwesome,
            title = status.name,
            subtitle = state.deviceProfile?.gpu?.renderer?.ifBlank { "Auto-detected GPU" } ?: "GPU probe ready",
            status = status,
            onToggle = onToggle
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = status.detail,
            style = MaterialTheme.typography.bodySmall,
            color = if (isDegraded) Color(0xFFFFE1AD) else FedoraColors.TextSecondary
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "DRIVER STACK OVERRIDE",
            style = MaterialTheme.typography.labelSmall,
            color = FedoraColors.TextMuted
        )
        Spacer(modifier = Modifier.height(8.dp))

        val options: List<Pair<String, GpuStack?>> = listOf(
            "Auto" to null,
            "Turnip+Zink" to GpuStack.TURNIP_ZINK,
            "VirGL+ANGLE" to GpuStack.VIRGL_ANGLE,
            "LLVMpipe" to GpuStack.LLVMPIPE
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (label, stack) ->
                val selected = state.gpuOverride == stack
                FilterChip(
                    selected = selected,
                    onClick = { onSelectOverride(stack) },
                    shape = CircleShape,
                    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                        selectedContainerColor = FedoraColors.PrimaryContainer,
                        labelColor = FedoraColors.TextSecondary,
                        selectedLabelColor = FedoraColors.Secondary
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = Color(0x289DC2FF),
                        selectedBorderColor = FedoraColors.Secondary
                    )
                )
            }
        }

        if (isDegraded) {
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onRetryGpu,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FedoraColors.Degraded,
                    contentColor = Color(0xFF1E1300)
                ),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Retry GPU", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun AudioBridgeCard(
    status: BridgeItemStatus,
    state: FedoraFlowUiState,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val audioCaps = state.deviceProfile?.audio
    val subtitle = if (audioCaps != null) {
        val backend = if (audioCaps.aaudioSupported) "AAudio + OpenSL ES" else "OpenSL ES"
        "$backend · ${audioCaps.nativeSampleRateHz / 1000} kHz"
    } else {
        "PulseAudio TCP bridge"
    }

    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        borderTint = healthColor(status.health).takeIf { status.health != BridgeHealth.STOPPED },
        contentPadding = 16.dp
    ) {
        BridgeCardHeader(
            icon = Icons.Rounded.GraphicEq,
            title = "Audio Bridge",
            subtitle = subtitle,
            status = status,
            onToggle = onToggle
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = status.detail,
            style = MaterialTheme.typography.bodySmall
        )
        status.endpoint?.let { endpoint ->
            Spacer(modifier = Modifier.height(8.dp))
            AccentTag(label = endpoint, color = FedoraColors.Secondary)
        }
    }
}

@Composable
private fun CameraBridgeCard(
    status: BridgeItemStatus,
    state: FedoraFlowUiState,
    onToggle: (Boolean) -> Unit,
    onToggleLens: () -> Unit,
    modifier: Modifier = Modifier
) {
    val camCount = state.deviceProfile?.cameras?.size ?: 0
    val lensLabel = if (state.cameraFrontFacing) "Front lens" else "Rear lens"

    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        borderTint = healthColor(status.health).takeIf { status.health != BridgeHealth.STOPPED },
        contentPadding = 16.dp
    ) {
        BridgeCardHeader(
            icon = Icons.Rounded.Videocam,
            title = "Camera Bridge",
            subtitle = "On-demand CameraX MJPEG · $camCount detected",
            status = status,
            onToggle = onToggle
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = status.detail,
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onToggleLens,
                shape = CircleShape,
                border = BorderStroke(1.dp, FedoraColors.GlassBorderStart),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = FedoraColors.TextPrimary),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cameraswitch,
                    contentDescription = "Switch camera lens",
                    modifier = Modifier.size(16.dp),
                    tint = FedoraColors.Secondary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(lensLabel, style = MaterialTheme.typography.labelMedium)
            }
            status.endpoint?.let { AccentTag(label = it, color = FedoraColors.Neutral) }
        }
    }
}

@Composable
private fun NotificationBridgeCard(
    status: BridgeItemStatus,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        borderTint = healthColor(status.health).takeIf { status.health != BridgeHealth.STOPPED },
        contentPadding = 16.dp
    ) {
        BridgeCardHeader(
            icon = Icons.Rounded.Notifications,
            title = "Notification Bridge",
            subtitle = "org.freedesktop.Notifications (D-Bus)",
            status = status,
            onToggle = onToggle
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = status.detail, style = MaterialTheme.typography.bodySmall)
        status.endpoint?.let { endpoint ->
            Spacer(modifier = Modifier.height(8.dp))
            AccentTag(label = endpoint, color = FedoraColors.PrimaryBright)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClipboardStorageCard(
    status: BridgeItemStatus,
    state: FedoraFlowUiState,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    GlassCard(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        borderTint = healthColor(status.health).takeIf { status.health != BridgeHealth.STOPPED },
        contentPadding = 16.dp
    ) {
        BridgeCardHeader(
            icon = Icons.Rounded.FolderShared,
            title = "Clipboard & Storage",
            subtitle = "Bidirectional sync + scoped folders",
            status = status,
            onToggle = onToggle
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = status.detail, style = MaterialTheme.typography.bodySmall)
        if (state.sharedFolders.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                state.sharedFolders.forEach { folder ->
                    AccentTag(
                        label = "${folder.name} · ${if (folder.accessible) "mounted" else "pending"}",
                        color = if (folder.accessible) FedoraColors.Healthy else FedoraColors.Degraded
                    )
                }
            }
        }
    }
}

@Composable
private fun BridgeCardHeader(
    icon: ImageVector,
    title: String,
    subtitle: String,
    status: BridgeItemStatus,
    onToggle: (Boolean) -> Unit
) {
    val color = healthColor(status.health)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(color.copy(alpha = 0.14f))
                    .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = FedoraColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusPill(label = healthLabel(status.health), color = color)
            Switch(
                checked = status.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color(0xFF041428),
                    checkedTrackColor = FedoraColors.PrimaryBright,
                    uncheckedThumbColor = FedoraColors.TextSecondary,
                    uncheckedTrackColor = FedoraColors.SurfaceVariant
                )
            )
        }
    }
}

@Composable
private fun PhantomProcessHealthCard(
    state: FedoraFlowUiState,
    onCopyAdbCommand: () -> Unit
) {
    val warning = state.phantomWarning
    val guidance = state.phantomGuidance
    val isWarningActive = !warning.isNullOrBlank()
    val apiLevel = state.deviceProfile?.sdkInt ?: Build.VERSION.SDK_INT
    val cardAccent = if (isWarningActive) FedoraColors.Degraded else FedoraColors.Healthy

    GlassCard(
        shape = RoundedCornerShape(26.dp),
        borderTint = cardAccent,
        contentPadding = 18.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(cardAccent.copy(alpha = 0.14f))
                        .border(1.dp, cardAccent.copy(alpha = 0.35f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isWarningActive) Icons.Rounded.WarningAmber else Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = cardAccent,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = "Phantom Process Killer (Signal 9)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Android API $apiLevel child-process monitor",
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextMuted
                    )
                }
            }
            StatusPill(
                label = if (isWarningActive) "Risk Detected" else "Protected / Ready",
                color = cardAccent
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AccentTag(
                label = if (state.shizukuInstalled) "Shizuku Detected" else "Shizuku Not Installed",
                color = if (state.shizukuInstalled) FedoraColors.Healthy else FedoraColors.Neutral
            )
            AccentTag(
                label = if (apiLevel >= 34) "Android 14+ Toggle Available" else "ADB Recommended",
                color = FedoraColors.Secondary
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = warning ?: guidance?.developerOptionNote
                ?: "No SIGKILL (exit 137) events detected. Keep Developer Options child-process limits disabled for uninterrupted desktop apps.",
            style = MaterialTheme.typography.bodySmall,
            color = if (isWarningActive) Color(0xFFFFE1AD) else FedoraColors.TextSecondary
        )

        if (guidance != null) {
            if (!guidance.shizukuActionText.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = guidance.shizukuActionText.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = FedoraColors.Healthy
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF050810))
                    .border(1.dp, Color(0x336E82A4), RoundedCornerShape(16.dp))
                    .padding(12.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = guidance.combinedAdbHint,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        ),
                        color = Color(0xFFD6E4FF)
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onCopyAdbCommand,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.adbCopiedFeedback) FedoraColors.Healthy else FedoraColors.PrimaryContainer,
                    contentColor = if (state.adbCopiedFeedback) Color(0xFF032316) else FedoraColors.Secondary
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Icon(
                    imageVector = if (state.adbCopiedFeedback) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (state.adbCopiedFeedback) "Copied ADB Command!" else "Copy ADB Command",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

@Composable
private fun PersistenceAndUpdatesCard(
    isBatteryExempt: Boolean,
    updateState: UpdateUiState,
    onRequestBatteryExemption: () -> Unit,
    onCheckForUpdates: () -> Unit
) {
    val accent = if (isBatteryExempt) FedoraColors.Healthy else FedoraColors.Degraded

    GlassCard(
        shape = RoundedCornerShape(26.dp),
        borderTint = accent,
        contentPadding = 18.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BatteryChargingFull,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = "24/7 Execution & Updates",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Installed v${BuildConfig.VERSION_NAME} · GitHub Releases self-updater",
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextMuted
                    )
                }
            }
            StatusPill(
                label = if (isBatteryExempt) "Unrestricted" else "Battery Limited",
                color = accent
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = if (isBatteryExempt) {
                "Android battery optimizations are disabled for FedoraFlow. Your Linux session stays alive 24/7 when minimized or locked."
            } else {
                "Allow unrestricted background battery usage so Android won't terminate FedoraFlow during long sessions or screen lock."
            },
            style = MaterialTheme.typography.bodySmall,
            color = FedoraColors.TextSecondary
        )

        updateState.statusMessage?.let { msg ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (updateState.availableUpdate != null) FedoraColors.Healthy else FedoraColors.Secondary
            )
        }
        updateState.errorMessage?.let { err ->
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = FedoraColors.Error
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!isBatteryExempt) {
                Button(
                    onClick = onRequestBatteryExemption,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FedoraColors.Degraded,
                        contentColor = Color(0xFF1E1300)
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Exempt Battery", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            OutlinedButton(
                onClick = onCheckForUpdates,
                enabled = !updateState.isChecking && !updateState.isDownloading,
                shape = CircleShape,
                border = BorderStroke(1.dp, FedoraColors.GlassBorderStart),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = FedoraColors.TextPrimary),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = FedoraColors.Secondary
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (updateState.isChecking) "Checking…" else "Check for Updates",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1
                )
            }
        }
    }
}
