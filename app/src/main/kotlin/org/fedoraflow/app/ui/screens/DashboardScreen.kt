package org.fedoraflow.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fedoraflow.app.BuildConfig
import org.fedoraflow.app.ai.AiRepairStatus
import org.fedoraflow.app.ui.FedoraFlowUiState
import org.fedoraflow.app.ui.FedoraUiLogic
import org.fedoraflow.app.ui.theme.AccentTag
import org.fedoraflow.app.ui.theme.FedoraColors
import org.fedoraflow.app.ui.theme.GlassCard
import org.fedoraflow.app.ui.theme.StatusPill
import org.fedoraflow.app.updater.UpdateUiState
import org.fedoraflow.core.model.DesktopEnvironment
import org.fedoraflow.core.model.DeviceProfile
import org.fedoraflow.core.model.DriverManifest
import org.fedoraflow.core.model.InstallStage
import org.fedoraflow.core.model.RuntimeMode

@Composable
fun DashboardScreen(
    state: FedoraFlowUiState,
    updateState: UpdateUiState,
    repairStatus: AiRepairStatus,
    isExpanded: Boolean,
    onInstallAndLaunch: () -> Unit,
    onLaunchExisting: () -> Unit,
    onShutdown: () -> Unit,
    onOpenWorkspace: () -> Unit,
    onSelectDesktop: (DesktopEnvironment) -> Unit,
    onRefreshHardware: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onOpenAiDrawer: () -> Unit,
    onDismissRepairCard: () -> Unit,
    modifier: Modifier = Modifier
) {
    var consoleExpanded by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = if (isExpanded) 24.dp else 16.dp, vertical = 14.dp)
    ) {
        DashboardHeader(
            fedoraVersion = state.fedoraVersionLabel,
            isRunning = state.sessionState.isRunning,
            hasUpdate = updateState.availableUpdate != null,
            aiActive = repairStatus.active,
            onRefreshHardware = onRefreshHardware,
            onCheckForUpdates = onCheckForUpdates,
            onOpenAiDrawer = onOpenAiDrawer
        )
        Spacer(modifier = Modifier.height(14.dp))

        if (isExpanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Column(
                    modifier = Modifier
                        .weight(0.47f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    HeroSetupCard(
                        state = state,
                        onPrimaryClick = {
                            when {
                                state.sessionState.isRunning -> onOpenWorkspace()
                                state.sessionState.isInstalled -> onLaunchExisting()
                                else -> onInstallAndLaunch()
                            }
                        },
                        onShutdown = onShutdown
                    )
                    AiRepairStatusCard(
                        status = repairStatus,
                        onOpenAiDrawer = onOpenAiDrawer,
                        onDismiss = onDismissRepairCard
                    )
                    DesktopPresetCard(
                        selectedDesktop = state.selectedDesktop,
                        enabled = !state.isBusy,
                        onSelectDesktop = onSelectDesktop
                    )
                    SetupStepperCard(state = state)
                    Spacer(modifier = Modifier.height(8.dp))
                }

                Column(
                    modifier = Modifier
                        .weight(0.53f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    HardwareIdentitySection(
                        profile = state.deviceProfile,
                        manifest = state.driverManifest,
                        avfFallbackNote = state.avfFallbackNote
                    )
                    CollapsibleConsoleCard(
                        logs = state.logs,
                        expanded = consoleExpanded,
                        onToggleExpand = { consoleExpanded = !consoleExpanded }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                HeroSetupCard(
                    state = state,
                    onPrimaryClick = {
                        when {
                            state.sessionState.isRunning -> onOpenWorkspace()
                            state.sessionState.isInstalled -> onLaunchExisting()
                            else -> onInstallAndLaunch()
                        }
                    },
                    onShutdown = onShutdown
                )
                AiRepairStatusCard(
                    status = repairStatus,
                    onOpenAiDrawer = onOpenAiDrawer,
                    onDismiss = onDismissRepairCard
                )
                if (state.isBusy || state.sessionState.stage != InstallStage.IDLE || state.sessionState.errorDetail != null) {
                    SetupStepperCard(state = state)
                }
                DesktopPresetCard(
                    selectedDesktop = state.selectedDesktop,
                    enabled = !state.isBusy,
                    onSelectDesktop = onSelectDesktop
                )
                HardwareIdentitySection(
                    profile = state.deviceProfile,
                    manifest = state.driverManifest,
                    avfFallbackNote = state.avfFallbackNote
                )
                CollapsibleConsoleCard(
                    logs = state.logs,
                    expanded = consoleExpanded,
                    onToggleExpand = { consoleExpanded = !consoleExpanded }
                )
                Spacer(modifier = Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun DashboardHeader(
    fedoraVersion: String,
    isRunning: Boolean,
    hasUpdate: Boolean,
    aiActive: Boolean,
    onRefreshHardware: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onOpenAiDrawer: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(FedoraColors.Primary, FedoraColors.Secondary)
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "f",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color(0xFF041022),
                    fontWeight = FontWeight.ExtraBold
                )
            }
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "FedoraFlow",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    AccentTag(
                        label = "Fedora $fedoraVersion ARM64",
                        color = FedoraColors.Secondary
                    )
                }
                Text(
                    text = if (isRunning) {
                        "v${BuildConfig.VERSION_NAME} · Desktop session active"
                    } else {
                        "v${BuildConfig.VERSION_NAME} · Zero-config Linux workstation"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = FedoraColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onOpenAiDrawer,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (aiActive) {
                            FedoraColors.Secondary.copy(alpha = 0.22f)
                        } else {
                            FedoraColors.SurfaceVariant.copy(alpha = 0.7f)
                        }
                    )
                    .border(
                        1.dp,
                        if (aiActive) FedoraColors.Secondary else FedoraColors.GlassBorderStart,
                        CircleShape
                    )
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = "Open AI Supervisor",
                    tint = FedoraColors.Secondary
                )
            }
            IconButton(
                onClick = onCheckForUpdates,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (hasUpdate) {
                            FedoraColors.Healthy.copy(alpha = 0.22f)
                        } else {
                            FedoraColors.SurfaceVariant.copy(alpha = 0.7f)
                        }
                    )
                    .border(
                        1.dp,
                        if (hasUpdate) FedoraColors.Healthy else FedoraColors.GlassBorderStart,
                        CircleShape
                    )
            ) {
                Icon(
                    imageVector = Icons.Rounded.SystemUpdate,
                    contentDescription = if (hasUpdate) "Update available" else "Check for updates",
                    tint = if (hasUpdate) FedoraColors.Healthy else FedoraColors.PrimaryBright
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
                    contentDescription = "Rescan hardware profile",
                    tint = FedoraColors.PrimaryBright
                )
            }
        }
    }
}

@Composable
private fun HeroSetupCard(
    state: FedoraFlowUiState,
    onPrimaryClick: () -> Unit,
    onShutdown: () -> Unit
) {
    val session = state.sessionState
    val animatedProgress by animateFloatAsState(
        targetValue = session.progress.coerceIn(0f, 1f),
        label = "setupProgress"
    )
    val statusColor = when {
        session.isRunning -> FedoraColors.Healthy
        session.stage == InstallStage.FAILED -> FedoraColors.Error
        state.isBusy -> FedoraColors.Secondary
        session.isInstalled -> FedoraColors.PrimaryBright
        else -> FedoraColors.Neutral
    }
    val statusText = when {
        session.isRunning -> "Running"
        session.stage == InstallStage.FAILED -> "Error"
        state.isBusy -> "Working"
        session.isInstalled -> "Installed"
        else -> "Ready"
    }

    GlassCard(
        shape = RoundedCornerShape(30.dp),
        borderTint = when {
            session.isRunning -> FedoraColors.Healthy
            session.stage == InstallStage.FAILED -> FedoraColors.Error
            state.isBusy -> FedoraColors.Primary
            else -> null
        },
        fillBrush = Brush.linearGradient(
            colors = listOf(
                Color(0xE6142341),
                Color(0xCC0B1324)
            )
        ),
        contentPadding = 22.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ONE-TAP WORKSTATION",
                style = MaterialTheme.typography.labelSmall,
                color = FedoraColors.Secondary
            )
            StatusPill(label = statusText, color = statusColor)
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = when {
                session.isRunning -> "Fedora Desktop is Live"
                session.isInstalled -> "Ready to Boot Your Desktop"
                else -> "Automatic Fedora Setup"
            },
            style = MaterialTheme.typography.displaySmall
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = session.statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = FedoraColors.TextSecondary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )

        if (!session.errorDetail.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = FedoraColors.Error.copy(alpha = 0.14f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, FedoraColors.Error.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = FedoraColors.Error,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = session.errorDetail.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFD0D8),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        if (state.isBusy || session.progress > 0f) {
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = session.stage.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = FedoraColors.TextPrimary
                )
                Text(
                    text = "${(animatedProgress * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = FedoraColors.Secondary
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape),
                color = FedoraColors.PrimaryBright,
                trackColor = FedoraColors.SurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(18.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onPrimaryClick,
                enabled = !state.isBusy,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (session.isRunning) FedoraColors.Healthy else FedoraColors.Primary,
                    contentColor = if (session.isRunning) Color(0xFF041C12) else FedoraColors.OnPrimary,
                    disabledContainerColor = FedoraColors.SurfaceElevated,
                    disabledContentColor = FedoraColors.TextSecondary
                ),
                contentPadding = PaddingValues(horizontal = 22.dp, vertical = 15.dp),
                modifier = Modifier.weight(1f)
            ) {
                if (state.isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = FedoraColors.Secondary
                    )
                } else {
                    Icon(
                        imageVector = when {
                            session.isRunning -> Icons.Rounded.OpenInNew
                            session.isInstalled -> Icons.Rounded.PlayArrow
                            else -> Icons.Rounded.RocketLaunch
                        },
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = FedoraUiLogic.computeInstallButtonLabel(
                        isInstalled = session.isInstalled,
                        isRunning = session.isRunning,
                        stage = session.stage
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (session.isRunning || state.isBusy) {
                OutlinedButton(
                    onClick = onShutdown,
                    shape = CircleShape,
                    border = BorderStroke(
                        1.dp,
                        FedoraColors.Error.copy(alpha = 0.55f)
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = FedoraColors.Error
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 15.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = "Stop session",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Stop", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopPresetCard(
    selectedDesktop: DesktopEnvironment,
    enabled: Boolean,
    onSelectDesktop: (DesktopEnvironment) -> Unit
) {
    GlassCard(shape = RoundedCornerShape(26.dp), contentPadding = 16.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Layers,
                contentDescription = null,
                tint = FedoraColors.PrimaryBright,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = "Desktop Preset",
                style = MaterialTheme.typography.titleMedium
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Choose the X11 desktop environment installed inside Fedora ARM64.",
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(modifier = Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DesktopEnvironment.entries.forEach { preset ->
                val selected = preset == selectedDesktop
                FilterChip(
                    selected = selected,
                    onClick = { onSelectDesktop(preset) },
                    enabled = enabled,
                    shape = CircleShape,
                    label = {
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Text(
                                text = preset.displayName,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                            Text(
                                text = "~${preset.approxSizeMb} MB download",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (selected) FedoraColors.Secondary else FedoraColors.TextMuted
                            )
                        }
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                        selectedContainerColor = FedoraColors.PrimaryContainer,
                        labelColor = FedoraColors.TextPrimary,
                        selectedLabelColor = FedoraColors.OnPrimary
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = enabled,
                        selected = selected,
                        borderColor = Color(0x289DC2FF),
                        selectedBorderColor = FedoraColors.PrimaryBright
                    )
                )
            }
        }
    }
}

@Composable
private fun SetupStepperCard(state: FedoraFlowUiState) {
    val steps = FedoraUiLogic.buildStageSteps(
        currentStage = state.sessionState.stage,
        errorDetail = state.sessionState.errorDetail
    )
    GlassCard(shape = RoundedCornerShape(26.dp), contentPadding = 16.dp) {
        Text(
            text = "Pipeline Stages",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            steps.forEach { step ->
                val tint = when {
                    step.isFailed -> FedoraColors.Error
                    step.isCompleted -> FedoraColors.Healthy
                    step.isCurrent -> FedoraColors.Secondary
                    else -> FedoraColors.TextMuted
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    when {
                        step.isCurrent -> CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = FedoraColors.Secondary
                        )
                        step.isCompleted -> Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = FedoraColors.Healthy,
                            modifier = Modifier.size(16.dp)
                        )
                        step.isFailed -> Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = FedoraColors.Error,
                            modifier = Modifier.size(16.dp)
                        )
                        else -> Box(
                            modifier = Modifier
                                .padding(horizontal = 3.dp)
                                .size(10.dp)
                                .border(1.5.dp, FedoraColors.TextMuted.copy(alpha = 0.6f), CircleShape)
                        )
                    }
                    Text(
                        text = step.label,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (step.isCurrent || step.isCompleted) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (step.isCurrent || step.isCompleted) FedoraColors.TextPrimary else tint,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${(step.stage.fraction * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = tint
                    )
                }
            }
        }
    }
}

@Composable
private fun HardwareIdentitySection(
    profile: DeviceProfile?,
    manifest: DriverManifest?,
    avfFallbackNote: String?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Detected Hardware Identity",
            style = MaterialTheme.typography.titleLarge
        )
        AccentTag(
            label = "Auto-Matched",
            color = FedoraColors.PrimaryBright
        )
    }

    if (profile == null || manifest == null) {
        GlassCard(shape = RoundedCornerShape(24.dp), contentPadding = 18.dp) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = FedoraColors.Secondary
                )
                Text(
                    text = "Scanning SoC clusters, Vulkan GPU drivers, memory, and AVF capabilities…",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
        return
    }

    val isAvf = manifest.runtimeMode == RuntimeMode.AVF_VM
    val avfCaveat = avfFallbackNote ?: profile.avf.blockedReason

    // Mode A AVF vs Mode B PRoot badge card
    GlassCard(
        shape = RoundedCornerShape(26.dp),
        borderTint = if (isAvf) FedoraColors.Healthy else FedoraColors.Primary,
        contentPadding = 16.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = if (isAvf) FedoraColors.Healthy else FedoraColors.PrimaryBright,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Execution Engine",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            StatusPill(
                label = if (isAvf) "Mode A · AVF VM" else "Mode B · PRoot",
                color = if (isAvf) FedoraColors.Healthy else FedoraColors.PrimaryBright
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = manifest.runtimeMode.displayName,
            style = MaterialTheme.typography.titleSmall,
            color = FedoraColors.TextPrimary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = manifest.runtimeReason,
            style = MaterialTheme.typography.bodySmall
        )
        if (!isAvf && !avfCaveat.isNullOrBlank() && avfCaveat != manifest.runtimeReason) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(FedoraColors.Degraded.copy(alpha = 0.12f))
                    .border(1.dp, FedoraColors.Degraded.copy(alpha = 0.28f), RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = FedoraColors.Degraded,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = avfCaveat,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFE1AD)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Guest allocation: ${manifest.vmMemoryMiB} MiB RAM · ${manifest.preferredThreads} threads · Topology: ${manifest.vmCpuTopology}",
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = FedoraColors.Secondary
        )
    }

    // SoC & Clusters card
    HardwareInfoCard(
        icon = Icons.Rounded.DeveloperBoard,
        title = "SoC & CPU Clusters",
        headline = profile.soc.model.ifBlank { profile.deviceModel },
        badge = profile.soc.architecture,
        accentColor = FedoraColors.PrimaryBright,
        details = listOf(
            "Vendor" to "${profile.soc.manufacturer} · ${profile.soc.hardware.ifBlank { "arm64" }}",
            "Topology" to FedoraUiLogic.computeClusterSummary(profile.soc.clusters, profile.soc.cpuCount),
            "Android" to "Android ${profile.androidRelease} (API ${profile.sdkInt})"
        )
    )

    // GPU & Vulkan Driver Stack card
    HardwareInfoCard(
        icon = Icons.Rounded.AutoAwesome,
        title = "GPU & Vulkan Driver Stack",
        headline = profile.gpu.renderer.ifBlank { profile.gpu.vendor.name },
        badge = profile.gpu.vendor.name,
        accentColor = FedoraColors.Secondary,
        details = listOf(
            "Vulkan API" to profile.gpu.vulkanApiVersion.ifBlank { "Unavailable" },
            "Matched Stack" to manifest.gpuStack.displayName,
            "Reason" to manifest.gpuReason
        )
    )

    // Memory / Storage / Display card
    val memUsedFraction = if (profile.memory.totalRamBytes > 0L) {
        ((profile.memory.totalRamBytes - profile.memory.availableRamBytes).toFloat() /
            profile.memory.totalRamBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    GlassCard(shape = RoundedCornerShape(24.dp), contentPadding = 16.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Monitor,
                    contentDescription = null,
                    tint = FedoraColors.Healthy,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Memory, Storage & Display",
                    style = MaterialTheme.typography.titleMedium
                )
            }
            AccentTag(
                label = "${profile.display.refreshRateHz.toInt()} Hz",
                color = FedoraColors.Healthy
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MetricTile(
                label = "Host RAM",
                value = FedoraUiLogic.formatBytesGiB(profile.memory.totalRamBytes),
                sub = "${FedoraUiLogic.formatBytesGiB(profile.memory.availableRamBytes)} free",
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = "Internal Storage",
                value = FedoraUiLogic.formatBytesGiB(profile.storage.availableInternalBytes),
                sub = "of ${FedoraUiLogic.formatBytesGiB(profile.storage.totalInternalBytes)}",
                modifier = Modifier.weight(1f)
            )
            MetricTile(
                label = "Panel",
                value = "${profile.display.widthPx}×${profile.display.heightPx}",
                sub = "${profile.display.densityDpi} dpi",
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { memUsedFraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape),
            color = FedoraColors.Healthy,
            trackColor = FedoraColors.SurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Memory pressure: ${(memUsedFraction * 100).toInt()}% host RAM in use · Supported rates: ${
                profile.display.supportedRefreshRates.joinToString(" / ") { "${it.toInt()} Hz" }
            }",
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = FedoraColors.TextMuted
        )
    }
}

@Composable
private fun HardwareInfoCard(
    icon: ImageVector,
    title: String,
    headline: String,
    badge: String,
    accentColor: Color,
    details: List<Pair<String, String>>
) {
    GlassCard(shape = RoundedCornerShape(24.dp), contentPadding = 16.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
                Text(text = title, style = MaterialTheme.typography.titleMedium)
            }
            AccentTag(label = badge, color = accentColor)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = headline,
            style = MaterialTheme.typography.titleSmall,
            color = FedoraColors.TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            details.forEach { (k, v) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = k,
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextMuted,
                        modifier = Modifier.width(96.dp)
                    )
                    Text(
                        text = v,
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(FedoraColors.SurfaceVariant.copy(alpha = 0.55f))
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = FedoraColors.TextMuted,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
            color = FedoraColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = sub,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 11.sp,
                fontFeatureSettings = "tnum"
            ),
            color = FedoraColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CollapsibleConsoleCard(
    logs: List<String>,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(logs.size, expanded) {
        if (expanded && logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    GlassCard(shape = RoundedCornerShape(24.dp), contentPadding = 0.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpand)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Terminal,
                    contentDescription = null,
                    tint = FedoraColors.Secondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Stage Console",
                    style = MaterialTheme.typography.titleMedium
                )
                AccentTag(
                    label = "${logs.size} lines",
                    color = FedoraColors.Neutral
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Collapse console" else "Expand console",
                tint = FedoraColors.TextSecondary
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                    .heightIn(min = 120.dp, max = 230.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF050810))
                    .border(1.dp, Color(0x286E82A4), RoundedCornerShape(16.dp))
                    .padding(10.dp)
            ) {
                if (logs.isEmpty()) {
                    Text(
                        text = "No runtime output yet. Tap Install & Launch Fedora to stream live setup logs.",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = FedoraColors.TextMuted
                    )
                } else {
                    SelectionContainer {
                        LazyColumn(
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            items(logs) { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    ),
                                    color = when {
                                        line.contains("ERROR", ignoreCase = true) ||
                                            line.contains("fail", ignoreCase = true) -> FedoraColors.Error
                                        line.contains("Warning", ignoreCase = true) ||
                                            line.contains("fallback", ignoreCase = true) -> FedoraColors.Degraded
                                        line.startsWith("[") -> FedoraColors.Secondary
                                        else -> Color(0xFFD2DCEF)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
