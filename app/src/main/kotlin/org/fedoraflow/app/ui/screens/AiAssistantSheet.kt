package org.fedoraflow.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.fedoraflow.app.ai.AiChatMessage
import org.fedoraflow.app.ai.AiRepairStatus
import org.fedoraflow.app.ui.theme.AccentTag
import org.fedoraflow.app.ui.theme.FedoraColors
import org.fedoraflow.app.ui.theme.GlassCard
import org.fedoraflow.app.ui.theme.StatusPill

private val QUICK_AI_PROMPTS = listOf(
    "Workspace status" to "Show workspace status",
    "Last logs" to "Show last 20 Stage Console log lines",
    "Restart X11" to "Restart X11 and clear stale Display :0 locks",
    "Use llvmpipe" to "Switch renderer to llvmpipe software mode",
    "Launch XFCE4" to "Launch XFCE4 desktop",
    "Launch LXQt" to "Launch LXQt desktop",
    "Shutdown" to "Shutdown workspace cleanly"
)

/**
 * Interactive modal bottom sheet allowing the user to inspect state, trigger actions,
 * and debug FedoraFlow in plain language via the embedded Firebase AI Logic supervisor.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiAssistantSheet(
    messages: List<AiChatMessage>,
    isBusy: Boolean,
    autoHealEnabled: Boolean,
    firebaseAiReady: Boolean,
    onToggleAutoHeal: (Boolean) -> Unit,
    onSendPrompt: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    var inputText by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    fun submit(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || isBusy) return
        onSendPrompt(trimmed)
        inputText = ""
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = FedoraColors.Surface,
        contentColor = FedoraColors.TextPrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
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
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(FedoraColors.PrimaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = FedoraColors.Secondary,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "AI Supervisor",
                            style = MaterialTheme.typography.titleMedium
                        )
                        StatusPill(
                            label = if (firebaseAiReady) "Firebase AI" else "Offline Heuristics",
                            color = if (firebaseAiReady) FedoraColors.Healthy else FedoraColors.Degraded
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Auto-Heal",
                        style = MaterialTheme.typography.labelMedium,
                        color = FedoraColors.TextSecondary
                    )
                    Switch(
                        checked = autoHealEnabled,
                        onCheckedChange = onToggleAutoHeal,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = FedoraColors.OnSecondary,
                            checkedTrackColor = FedoraColors.Secondary,
                            uncheckedThumbColor = FedoraColors.Neutral,
                            uncheckedTrackColor = FedoraColors.SurfaceVariant
                        )
                    )
                }
            }

            // Chat transcript
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 340.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF060A13))
                    .border(1.dp, Color(0x286E82A4), RoundedCornerShape(20.dp))
                    .padding(12.dp)
            ) {
                LazyColumn(
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(messages, key = { it.id }) { msg ->
                        ChatBubble(msg)
                    }
                    if (isBusy) {
                        item(key = "typing") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(vertical = 4.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = FedoraColors.Secondary
                                )
                                Text(
                                    text = "Inspecting FedoraFlow state…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = FedoraColors.TextMuted
                                )
                            }
                        }
                    }
                }
            }

            // Quick commands row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                QUICK_AI_PROMPTS.forEach { (label, prompt) ->
                    FilterChip(
                        selected = false,
                        onClick = { submit(prompt) },
                        enabled = !isBusy,
                        shape = CircleShape,
                        label = {
                            Text(text = label, style = MaterialTheme.typography.labelMedium)
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.7f),
                            labelColor = FedoraColors.TextPrimary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = !isBusy,
                            selected = false,
                            borderColor = Color(0x2E9DC2FF)
                        )
                    )
                }
            }

            // Text prompt input
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = {
                        Text(
                            text = "Ask AI to debug logs, restart X11, or patch scripts…",
                            style = MaterialTheme.typography.bodySmall,
                            color = FedoraColors.TextMuted
                        )
                    },
                    singleLine = true,
                    enabled = !isBusy,
                    shape = CircleShape,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit(inputText) }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FedoraColors.Secondary,
                        unfocusedBorderColor = Color(0x386E82A4),
                        focusedContainerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.55f),
                        unfocusedContainerColor = FedoraColors.SurfaceVariant.copy(alpha = 0.35f),
                        focusedTextColor = FedoraColors.TextPrimary,
                        unfocusedTextColor = FedoraColors.TextPrimary,
                        cursorColor = FedoraColors.Secondary
                    ),
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { submit(inputText) },
                    enabled = !isBusy && inputText.isNotBlank(),
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(
                            if (!isBusy && inputText.isNotBlank()) FedoraColors.Primary else FedoraColors.SurfaceVariant
                        )
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Send prompt",
                        tint = FedoraColors.OnPrimary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(message: AiChatMessage) {
    when (message.role) {
        "user" -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                    .background(FedoraColors.PrimaryContainer)
                    .border(
                        1.dp,
                        FedoraColors.PrimaryBright.copy(alpha = 0.35f),
                        RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = FedoraColors.TextPrimary
                )
            }
        }

        "tool" -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(FedoraColors.SurfaceVariant.copy(alpha = 0.5f))
                .border(1.dp, Color(0x225CE1E6), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Terminal,
                contentDescription = null,
                tint = FedoraColors.Secondary,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                ),
                color = FedoraColors.Secondary
            )
        }

        else -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .clip(RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp))
                    .background(FedoraColors.SurfaceVariant.copy(alpha = 0.72f))
                    .border(
                        BorderStroke(1.dp, Color(0x289DC2FF)),
                        RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = FedoraColors.TextPrimary
                )
            }
        }
    }
}

/**
 * Concise, collapsible step-by-step status card displayed whenever the autonomous Auto-Heal
 * supervisor diagnoses or repairs a launch/X11/GPU/script failure.
 */
@Composable
fun AiRepairStatusCard(
    status: AiRepairStatus,
    onOpenAiDrawer: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shouldShow = remember(status) {
        status.active || status.summary != null || status.steps.isNotEmpty()
    }
    if (!shouldShow) return

    var expanded by rememberSaveable { mutableStateOf(true) }
    val accent = when {
        status.active -> FedoraColors.Secondary
        status.succeeded == true -> FedoraColors.Healthy
        status.succeeded == false -> FedoraColors.Error
        else -> FedoraColors.PrimaryBright
    }

    GlassCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        borderTint = accent,
        contentPadding = 14.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                when {
                    status.active -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = accent
                    )
                    status.succeeded == true -> Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp)
                    )
                    else -> Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column {
                    Text(
                        text = if (status.active) "Auto-Heal Diagnosing…" else "Auto-Heal Report",
                        style = MaterialTheme.typography.titleSmall,
                        color = FedoraColors.TextPrimary
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AccentTag(
                            label = "Attempt ${status.attempt}/${status.maxAttempts}",
                            color = accent
                        )
                        if (!status.firebaseAiActive) {
                            Text(
                                text = "Local fallback",
                                style = MaterialTheme.typography.labelSmall,
                                color = FedoraColors.Degraded
                            )
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.size(30.dp)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) "Collapse repair details" else "Expand repair details",
                        tint = FedoraColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                if (!status.active) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss repair card",
                            tint = FedoraColors.TextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(
                modifier = Modifier.padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                status.summary?.let { summary ->
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = FedoraColors.TextPrimary,
                        fontWeight = FontWeight.Medium
                    )
                }
                if (status.steps.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF060A13))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        status.steps.takeLast(6).forEach { step ->
                            Text(
                                text = "• $step",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp
                                ),
                                color = FedoraColors.TextSecondary
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onOpenAiDrawer) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = FedoraColors.Secondary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Open AI Drawer",
                            style = MaterialTheme.typography.labelMedium,
                            color = FedoraColors.Secondary
                        )
                    }
                }
            }
        }
    }
}
