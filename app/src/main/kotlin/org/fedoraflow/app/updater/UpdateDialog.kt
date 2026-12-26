package org.fedoraflow.app.updater

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.fedoraflow.app.ui.theme.AccentTag
import org.fedoraflow.app.ui.theme.FedoraColors
import java.util.Locale

@Composable
fun UpdateAvailableDialog(
    state: UpdateUiState,
    onDownloadAndInstall: () -> Unit,
    onAllowUnknownApps: () -> Unit,
    onDismiss: () -> Unit
) {
    val update = state.availableUpdate ?: return
    if (!state.dialogVisible) return

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FedoraColors.Surface,
        titleContentColor = FedoraColors.TextPrimary,
        textContentColor = FedoraColors.TextSecondary,
        shape = RoundedCornerShape(28.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = FedoraColors.Secondary,
                modifier = Modifier.size(30.dp)
            )
        },
        title = {
            Text(
                text = "Update Available",
                style = MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AccentTag(label = "v${state.currentVersion}", color = FedoraColors.TextMuted)
                    Text("→", color = FedoraColors.Secondary, fontWeight = FontWeight.Bold)
                    AccentTag(label = update.tagName, color = FedoraColors.Healthy)
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = update.releaseName,
                        style = MaterialTheme.typography.titleSmall,
                        color = FedoraColors.TextPrimary
                    )
                    Text(
                        text = update.changelog,
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextSecondary
                    )
                }

                if (state.isDownloading) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { state.downloadProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(CircleShape),
                            color = FedoraColors.Secondary,
                            trackColor = FedoraColors.SurfaceVariant
                        )
                        val pct = (state.downloadProgress * 100f).toInt()
                        val dlMb = state.downloadedBytes / (1024.0 * 1024.0)
                        val totMb = state.totalBytes / (1024.0 * 1024.0)
                        Text(
                            text = if (state.totalBytes > 0L) {
                                String.format(Locale.US, "Downloading… %d%% (%.1f / %.1f MB)", pct, dlMb, totMb)
                            } else {
                                String.format(Locale.US, "Downloading… %.1f MB", dlMb)
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = FedoraColors.Secondary
                        )
                    }
                }

                if (state.needsInstallPermission) {
                    OutlinedButton(
                        onClick = onAllowUnknownApps,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Security,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = FedoraColors.Degraded
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Allow Install Unknown Apps",
                            color = FedoraColors.Degraded,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                state.errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.Error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDownloadAndInstall,
                enabled = !state.isDownloading,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FedoraColors.Primary,
                    contentColor = Color.White
                ),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (state.readyApkFile != null) "Install Update" else "Download & Install",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !state.isDownloading
            ) {
                Text("Later", color = FedoraColors.TextSecondary)
            }
        }
    )
}
