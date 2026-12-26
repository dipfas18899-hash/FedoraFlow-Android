package org.fedoraflow.app.updater

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.fedoraflow.app.BuildConfig
import org.fedoraflow.app.FedoraFlowApp
import org.fedoraflow.app.MainActivity
import java.io.File

data class UpdateUiState(
    val currentVersion: String = BuildConfig.VERSION_NAME,
    val isChecking: Boolean = false,
    val availableUpdate: AvailableUpdate? = null,
    val dialogVisible: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val readyApkFile: File? = null,
    val needsInstallPermission: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val lastCheckedEpochMs: Long? = null
)

/**
 * Coordinates Bitwarden-style periodic background and manual GitHub Release update checks,
 * native update notifications when backgrounded, APK download progress, and install handoff.
 */
class UpdateManager(
    private val context: Context,
    private val client: GitHubUpdateClient = GitHubUpdateClient(
        repository = BuildConfig.GITHUB_REPO,
        currentVersion = BuildConfig.VERSION_NAME,
        preferDebugSigned = BuildConfig.DEBUG
    ),
    private val installer: ApkInstaller = ApkInstaller(context),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    @Volatile
    private var appInForeground = false

    @Volatile
    private var lastNotifiedTag: String? = null

    private var periodicJob: Job? = null
    private var downloadJob: Job? = null

    fun setAppInForeground(inForeground: Boolean) {
        appInForeground = inForeground
        if (inForeground && _state.value.needsInstallPermission && installer.canRequestPackageInstalls()) {
            _state.update { it.copy(needsInstallPermission = false) }
            _state.value.readyApkFile?.let { apk ->
                installer.launchInstaller(apk)
            }
        }
    }

    fun startPeriodicChecks(intervalMs: Long = DEFAULT_CHECK_INTERVAL_MS) {
        if (periodicJob?.isActive == true) return
        periodicJob = scope.launch {
            while (isActive) {
                checkForUpdates(manual = false)
                delay(intervalMs)
            }
        }
    }

    fun stopPeriodicChecks() {
        periodicJob?.cancel()
        periodicJob = null
    }

    fun checkForUpdates(manual: Boolean = false) {
        if (_state.value.isChecking || _state.value.isDownloading) return
        scope.launch {
            _state.update {
                it.copy(
                    isChecking = true,
                    errorMessage = null,
                    statusMessage = if (manual) "Checking GitHub Releases…" else it.statusMessage
                )
            }
            val result = client.fetchLatestUpdate()
            val now = System.currentTimeMillis()
            result.onSuccess { update ->
                if (update != null) {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            availableUpdate = update,
                            dialogVisible = manual || appInForeground || it.dialogVisible,
                            statusMessage = "Update ${update.tagName} available",
                            errorMessage = null,
                            lastCheckedEpochMs = now
                        )
                    }
                    if (!appInForeground && lastNotifiedTag != update.tagName) {
                        postUpdateNotification(update)
                        lastNotifiedTag = update.tagName
                    }
                } else {
                    _state.update {
                        it.copy(
                            isChecking = false,
                            availableUpdate = null,
                            dialogVisible = false,
                            statusMessage = if (manual) {
                                "You're up to date (v${BuildConfig.VERSION_NAME})"
                            } else {
                                null
                            },
                            errorMessage = null,
                            lastCheckedEpochMs = now
                        )
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Update check failed: ${err.message}")
                _state.update {
                    it.copy(
                        isChecking = false,
                        errorMessage = if (manual) "Update check failed: ${err.message}" else null,
                        statusMessage = null,
                        lastCheckedEpochMs = now
                    )
                }
            }
        }
    }

    fun showDialogIfUpdateAvailable() {
        if (_state.value.availableUpdate != null) {
            _state.update { it.copy(dialogVisible = true) }
        } else {
            checkForUpdates(manual = true)
        }
    }

    fun dismissDialog() {
        if (!_state.value.isDownloading) {
            _state.update { it.copy(dialogVisible = false) }
        }
    }

    fun openUnknownAppsSettings() {
        installer.openUnknownAppsSettings()
    }

    fun downloadAndInstall() {
        val update = _state.value.availableUpdate ?: return
        if (_state.value.isDownloading) return

        // If we already downloaded this exact APK, just verify permission & install.
        val cached = _state.value.readyApkFile
        if (cached != null && cached.isFile && cached.name.contains(update.versionName)) {
            if (!installer.canRequestPackageInstalls()) {
                _state.update { it.copy(needsInstallPermission = true) }
                installer.openUnknownAppsSettings()
            } else {
                installer.launchInstaller(cached)
            }
            return
        }

        downloadJob = scope.launch {
            _state.update {
                it.copy(
                    isDownloading = true,
                    downloadProgress = 0f,
                    downloadedBytes = 0L,
                    totalBytes = update.apkAsset.sizeBytes,
                    errorMessage = null,
                    statusMessage = "Downloading ${update.apkAsset.name}…"
                )
            }
            try {
                val apkFile = installer.downloadApk(
                    asset = update.apkAsset,
                    userAgent = "FedoraFlow-Android/${BuildConfig.VERSION_NAME}",
                    onProgress = { progress ->
                        _state.update {
                            it.copy(
                                downloadProgress = progress.fraction,
                                downloadedBytes = progress.downloadedBytes,
                                totalBytes = progress.totalBytes
                            )
                        }
                    }
                )
                val canInstall = installer.canRequestPackageInstalls()
                _state.update {
                    it.copy(
                        isDownloading = false,
                        downloadProgress = 1f,
                        readyApkFile = apkFile,
                        needsInstallPermission = !canInstall,
                        statusMessage = if (canInstall) {
                            "Launching package installer…"
                        } else {
                            "Allow 'Install unknown apps' to finish installing ${update.tagName}"
                        }
                    )
                }
                if (canInstall) {
                    installer.launchInstaller(apkFile)
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(isDownloading = false, statusMessage = "Download cancelled")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "APK download failed", t)
                _state.update {
                    it.copy(
                        isDownloading = false,
                        errorMessage = "Download failed: ${t.message ?: t::class.java.simpleName}",
                        statusMessage = null
                    )
                }
            }
        }
    }

    private fun postUpdateNotification(update: AvailableUpdate) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPDATE_DIALOG, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            REQ_OPEN_UPDATE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, FedoraFlowApp.CHANNEL_UPDATES_ID)
            .setSmallIcon(com.termux.x11.R.drawable.ic_x11_icon)
            .setContentTitle("FedoraFlow ${update.tagName} available")
            .setContentText("Tap to view changelog and install update (current v${BuildConfig.VERSION_NAME}).")
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }.onFailure { err ->
            Log.w(TAG, "Unable to post update notification: ${err.message}")
        }
    }

    companion object {
        const val EXTRA_OPEN_UPDATE_DIALOG = "org.fedoraflow.app.extra.OPEN_UPDATE_DIALOG"
        const val DEFAULT_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
        private const val NOTIFICATION_ID = 4409
        private const val REQ_OPEN_UPDATE = 202
        private const val TAG = "UpdateManager"
    }
}
