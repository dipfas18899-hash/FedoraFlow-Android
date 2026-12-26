package org.fedoraflow.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.fedoraflow.app.service.X11HostService
import org.fedoraflow.app.ui.FedoraFlowNavHost
import org.fedoraflow.app.ui.FedoraFlowViewModel
import org.fedoraflow.app.ui.theme.FedoraFlowTheme
import org.fedoraflow.app.updater.UpdateManager

class MainActivity : ComponentActivity() {

    private val viewModel: FedoraFlowViewModel by viewModels {
        FedoraFlowViewModel.factory(FedoraFlowApp.from(this))
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.onPermissionsResult(results)
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.permissionEvents.collect { event ->
                    val missing = event.permissions.filter { perm ->
                        checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isNotEmpty()) {
                        runCatching {
                            permissionLauncher.launch(missing.toTypedArray())
                        }
                    }
                }
            }
        }

        handleUpdateIntent(intent)
        // Auto-start embedded Display :0 X11 server in its dedicated foreground service.
        X11HostService.start(this)
        // Check GitHub Releases automatically on launch.
        FedoraFlowApp.from(this).container.updateManager.checkForUpdates(manual = false)

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            val configuration = LocalConfiguration.current
            val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val isExpanded = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded ||
                (windowSizeClass.widthSizeClass == WindowWidthSizeClass.Medium && isLandscape)

            FedoraFlowTheme {
                FedoraFlowNavHost(
                    viewModel = viewModel,
                    isExpanded = isExpanded
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUpdateIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        FedoraFlowApp.from(this).container.updateManager.setAppInForeground(true)
        viewModel.refreshBatteryOptimizationState()
    }

    override fun onStop() {
        FedoraFlowApp.from(this).container.updateManager.setAppInForeground(false)
        super.onStop()
    }

    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(UpdateManager.EXTRA_OPEN_UPDATE_DIALOG, false) == true) {
            intent.removeExtra(UpdateManager.EXTRA_OPEN_UPDATE_DIALOG)
            FedoraFlowApp.from(this).container.updateManager.showDialogIfUpdateAvailable()
        }
    }
}
