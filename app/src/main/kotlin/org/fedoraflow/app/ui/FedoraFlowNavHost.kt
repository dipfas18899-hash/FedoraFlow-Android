package org.fedoraflow.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import org.fedoraflow.app.ui.screens.AiAssistantSheet
import org.fedoraflow.app.ui.screens.DashboardScreen
import org.fedoraflow.app.ui.screens.TelemetryScreen
import org.fedoraflow.app.ui.screens.WorkspaceScreen
import org.fedoraflow.app.ui.theme.FedoraColors
import org.fedoraflow.app.updater.UpdateAvailableDialog

enum class FedoraRoute(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    Dashboard("dashboard", "Setup", Icons.Rounded.RocketLaunch),
    Telemetry("telemetry", "Hardware", Icons.Rounded.Memory),
    Workspace("workspace", "Workspace", Icons.Rounded.DesktopWindows)
}

@Composable
fun FedoraFlowNavHost(
    viewModel: FedoraFlowViewModel,
    isExpanded: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val autoHealEnabled by viewModel.autoHealEnabled.collectAsStateWithLifecycle()
    val repairStatus by viewModel.repairStatus.collectAsStateWithLifecycle()
    val aiMessages by viewModel.aiMessages.collectAsStateWithLifecycle()
    val isAiChatBusy by viewModel.isAiChatBusy.collectAsStateWithLifecycle()
    var showAiSheet by rememberSaveable { mutableStateOf(false) }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val isWorkspace = currentDestination?.route == FedoraRoute.Workspace.route

    LaunchedEffect(viewModel) {
        viewModel.openWorkspaceEvents.collect {
            navController.navigate(FedoraRoute.Workspace.route) {
                launchSingleTop = true
            }
        }
    }

    fun navigateTo(route: FedoraRoute) {
        navController.navigate(route.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val backgroundBrush = Brush.radialGradient(
        colors = listOf(
            FedoraColors.GlowBlue,
            FedoraColors.GlowCyan.copy(alpha = 0.08f),
            FedoraColors.Background
        ),
        radius = 1200f
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FedoraColors.Background)
            .background(backgroundBrush)
    ) {
        val navContent: @Composable (Modifier) -> Unit = { contentModifier ->
            NavHost(
                navController = navController,
                startDestination = FedoraRoute.Dashboard.route,
                modifier = contentModifier
            ) {
                composable(FedoraRoute.Dashboard.route) {
                    DashboardScreen(
                        state = uiState,
                        updateState = updateState,
                        repairStatus = repairStatus,
                        isExpanded = isExpanded,
                        onInstallAndLaunch = viewModel::installAndLaunch,
                        onLaunchExisting = viewModel::launchExisting,
                        onShutdown = viewModel::shutdownSession,
                        onOpenWorkspace = { navigateTo(FedoraRoute.Workspace) },
                        onSelectDesktop = viewModel::selectDesktop,
                        onRefreshHardware = viewModel::refreshHardwareProfile,
                        onCheckForUpdates = viewModel::checkForUpdates,
                        onOpenAiDrawer = { showAiSheet = true },
                        onDismissRepairCard = viewModel::dismissRepairCard
                    )
                }

                composable(FedoraRoute.Telemetry.route) {
                    TelemetryScreen(
                        state = uiState,
                        updateState = updateState,
                        isExpanded = isExpanded,
                        onToggleBridge = viewModel::toggleBridge,
                        onSelectGpuOverride = viewModel::selectGpuOverride,
                        onRetryGpu = viewModel::retryGpuAcceleration,
                        onToggleCameraLens = viewModel::toggleCameraLens,
                        onCopyAdbCommand = { viewModel.copyAdbCommand(context) },
                        onRefreshHardware = viewModel::refreshHardwareProfile,
                        onRequestBatteryExemption = { viewModel.requestBatteryOptimizationExemption(context) },
                        onCheckForUpdates = viewModel::checkForUpdates
                    )
                }

                composable(FedoraRoute.Workspace.route) {
                    WorkspaceScreen(
                        state = uiState,
                        displayBridge = viewModel.displayBridge,
                        autoHealEnabled = autoHealEnabled,
                        repairStatus = repairStatus,
                        onToggleAutoHeal = viewModel::toggleAutoHeal,
                        onOpenAiDrawer = { showAiSheet = true },
                        onDismissRepairCard = viewModel::dismissRepairCard,
                        onRestartX11 = { viewModel.restartX11Host(cleanLocks = true) },
                        onOpenNativeHost = { viewModel.openNativeX11Host(context) },
                        onRetryGpu = viewModel::retryGpuAcceleration,
                        onReconnectMedia = viewModel::reconnectMediaBridges,
                        onToggleCameraLens = viewModel::toggleCameraLens,
                        onUpdateScaling = viewModel::updateScaling,
                        onSetTouchMode = viewModel::setTouchMode,
                        onShutdown = viewModel::shutdownSession,
                        onExitWorkspace = { navigateTo(FedoraRoute.Dashboard) }
                    )
                }
            }
        }

        when {
            isWorkspace -> {
                // Full edge-to-edge desktop canvas without navigation chrome.
                navContent(Modifier.fillMaxSize())
            }

            isExpanded -> {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                ) {
                    NavigationRail(
                        containerColor = FedoraColors.ChromeBackdrop,
                        contentColor = FedoraColors.TextPrimary,
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(84.dp),
                        header = {
                            Spacer(modifier = Modifier.height(10.dp))
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        Brush.linearGradient(
                                            listOf(FedoraColors.Primary, FedoraColors.Secondary)
                                        )
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "f",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = Color(0xFF041022),
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Spacer(modifier = Modifier.height(14.dp))
                        }
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            FedoraRoute.entries.forEach { dest ->
                                val selected = currentDestination?.hierarchy?.any {
                                    it.route == dest.route
                                } == true
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { navigateTo(dest) },
                                    icon = {
                                        Box {
                                            Icon(
                                                imageVector = dest.icon,
                                                contentDescription = dest.label
                                            )
                                            if (dest == FedoraRoute.Workspace && uiState.sessionState.isRunning) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.TopEnd)
                                                        .size(7.dp)
                                                        .background(FedoraColors.Healthy, CircleShape)
                                                )
                                            }
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = dest.label,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = FedoraColors.Secondary,
                                        selectedTextColor = FedoraColors.Secondary,
                                        unselectedIconColor = FedoraColors.TextMuted,
                                        unselectedTextColor = FedoraColors.TextMuted,
                                        indicatorColor = FedoraColors.PrimaryContainer
                                    )
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(Color(0x228BB6FF))
                    )

                    navContent(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            }

            else -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    navContent(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.statusBars)
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(FedoraColors.ChromeBackdrop)
                            .windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(Color(0x228BB6FF))
                        )
                        NavigationBar(
                            containerColor = Color.Transparent,
                            tonalElevation = 0.dp
                        ) {
                            FedoraRoute.entries.forEach { dest ->
                                val selected = currentDestination?.hierarchy?.any {
                                    it.route == dest.route
                                } == true
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateTo(dest) },
                                    icon = {
                                        Box {
                                            Icon(
                                                imageVector = dest.icon,
                                                contentDescription = dest.label
                                            )
                                            if (dest == FedoraRoute.Workspace && uiState.sessionState.isRunning) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.TopEnd)
                                                        .size(7.dp)
                                                        .background(FedoraColors.Healthy, CircleShape)
                                                )
                                            }
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = dest.label,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = FedoraColors.Secondary,
                                        selectedTextColor = FedoraColors.Secondary,
                                        unselectedIconColor = FedoraColors.TextMuted,
                                        unselectedTextColor = FedoraColors.TextMuted,
                                        indicatorColor = FedoraColors.PrimaryContainer
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        UpdateAvailableDialog(
            state = updateState,
            onDownloadAndInstall = viewModel::downloadAndInstallUpdate,
            onAllowUnknownApps = viewModel::openUnknownAppsSettings,
            onDismiss = viewModel::dismissUpdateDialog
        )

        if (showAiSheet) {
            AiAssistantSheet(
                messages = aiMessages,
                isBusy = isAiChatBusy,
                autoHealEnabled = autoHealEnabled,
                firebaseAiReady = viewModel.isFirebaseAiReady,
                onToggleAutoHeal = viewModel::toggleAutoHeal,
                onSendPrompt = viewModel::sendAiPrompt,
                onDismiss = { showAiSheet = false }
            )
        }
    }
}
