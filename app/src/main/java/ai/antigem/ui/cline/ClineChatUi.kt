package ai.antigem.ui.cline

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.cline.ClinePendingPermission
import ai.antigem.data.agent.cline.ClinePreferences
import ai.antigem.data.agent.cline.ClineState
import ai.antigem.ui.components.ClineAccent

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ClineModeBar(
    mode: String,
    autoApprove: Boolean,
    state: ClineState,
    onSetMode: (String) -> Unit,
    onSetAutoApprove: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (state.isBlocking) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Cline: ${state.label}",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = when (state) {
                                ClineState.NOT_INSTALLED -> "Install Cline CLI from Settings → Cline."
                                ClineState.NOT_CONFIGURED -> "Add an API key or sign in under Settings → Cline."
                                ClineState.OFFLINE -> "Bridge server is offline."
                                else -> "Open Settings → Cline to configure."
                            },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onOpenSettings) {
                        Text("Settings", fontSize = 12.sp)
                    }
                }
            }
        }

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.Center
        ) {
            val isPlan = mode == ClinePreferences.MODE_PLAN
            FilterChip(
                selected = !isPlan,
                onClick = { onSetMode(ClinePreferences.MODE_ACT) },
                label = { Text("Act", fontSize = 11.5.sp) },
                leadingIcon = { Icon(Icons.Outlined.Bolt, contentDescription = null, modifier = Modifier.size(14.dp)) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                    selectedLabelColor = ClineAccent,
                    selectedLeadingIconColor = ClineAccent
                )
            )
            FilterChip(
                selected = isPlan,
                onClick = { onSetMode(ClinePreferences.MODE_PLAN) },
                label = { Text("Plan", fontSize = 11.5.sp) },
                leadingIcon = { Icon(Icons.Outlined.Description, contentDescription = null, modifier = Modifier.size(14.dp)) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                    selectedLabelColor = ClineAccent,
                    selectedLeadingIconColor = ClineAccent
                )
            )
            FilterChip(
                selected = autoApprove,
                onClick = { onSetAutoApprove(!autoApprove) },
                label = { Text(if (autoApprove) "Auto-approve: ON" else "Ask approvals", fontSize = 11.5.sp) },
                leadingIcon = { Icon(Icons.Outlined.Security, contentDescription = null, modifier = Modifier.size(14.dp)) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                    selectedLabelColor = ClineAccent,
                    selectedLeadingIconColor = ClineAccent
                )
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ClinePermissionBanner(
    pending: List<ClinePendingPermission>,
    onAnswer: (key: String, optionId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val first = pending.firstOrNull() ?: return
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, ClineAccent.copy(alpha = 0.45f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Security, contentDescription = null, tint = ClineAccent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = first.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (pending.size > 1) {
                    Text(
                        text = "+${pending.size - 1}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (first.rawInput.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = first.rawInput.take(300),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (opt in first.options) {
                    val isReject = opt.kind.startsWith("reject")
                    if (isReject) {
                        OutlinedButton(onClick = { onAnswer(first.key, opt.optionId) }) {
                            Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(opt.name, fontSize = 12.sp)
                        }
                    } else {
                        Button(
                            onClick = { onAnswer(first.key, opt.optionId) },
                            colors = ButtonDefaults.buttonColors(containerColor = ClineAccent, contentColor = Color.White)
                        ) {
                            Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(opt.name, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

// ChatScreen's nested lambdas sit right at the 255-argument Dalvik register limit; reading the singleton ViewModel
// inside leaf composables keeps Cline from adding captured locals to ChatScreen's outer lambdas.

@Composable
fun isClineChatOnScreen(): Boolean =
    ai.antigem.ui.chat.ChatViewModelHolder.peek()?.activeAgent?.collectAsState()?.value ==
        ai.antigem.domain.model.AgentKind.CLINE

@Composable
fun clineStateOnScreen(): ClineState =
    ai.antigem.ui.chat.ChatViewModelHolder.peek()?.clineBackend?.state?.collectAsState()?.value
        ?: ClineState.CHECKING

@Composable
fun hasClinePendingPermissionsOnScreen(): Boolean =
    ai.antigem.ui.chat.ChatViewModelHolder.peek()?.clineBackend?.pendingPermissions?.collectAsState()?.value?.isNotEmpty() == true

fun openClineSettings() {
    ai.antigem.ui.chat.ChatViewModelHolder.peek()
        ?.requestSettingsSection(ai.antigem.ui.settings.SettingsSection.CLINE.name)
}

@Composable
fun ClineControlsStripOnScreen() {
    val backend = ai.antigem.ui.chat.ChatViewModelHolder.peek()?.clineBackend ?: return
    val pending by backend.pendingPermissions.collectAsState()
    val state by backend.state.collectAsState()
    val mode by backend.mode.collectAsState()
    val autoApprove by backend.autoApprove.collectAsState()
    if (pending.isNotEmpty()) {
        ClinePermissionBanner(
            pending = pending,
            onAnswer = { key, optionId -> backend.answerPermission(key, optionId) }
        )
    }
    ClineModeBar(
        mode = mode,
        autoApprove = autoApprove,
        state = state,
        onSetMode = { backend.setMode(it) },
        onSetAutoApprove = { backend.setAutoApprove(it) },
        onOpenSettings = { openClineSettings() }
    )
}

@Composable
fun ClineSetupPromptOnScreen(
    waitingMessage: String,
    secondaryLabel: String,
    onSecondary: () -> Unit
) {
    val backend = ai.antigem.ui.chat.ChatViewModelHolder.peek()?.clineBackend ?: return
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val serverStatus by ai.antigem.data.local.LocalServerManager.status.collectAsState()
    val serverRestarting = serverStatus is ai.antigem.data.local.LocalServerStatus.Starting ||
        serverStatus is ai.antigem.data.local.LocalServerStatus.Stopping
    val context = LocalContext.current
    val entry = ai.antigem.ui.agents.clineStatusEntry(
        state = state,
        status = status,
        serverRestarting = serverRestarting,
        onSetup = {
            if (state == ClineState.NOT_INSTALLED) backend.installCli()
            openClineSettings()
        },
        onRestartServer = { ai.antigem.data.local.LocalServerManager.restartServer(context) },
        onRetry = { backend.retryConnections() }
    )
    ai.antigem.ui.agents.AgentSetupPrompt(
        agent = ai.antigem.domain.model.AgentKind.CLINE,
        title = when (state) {
            ClineState.CHECKING -> "Starting Cline…"
            ClineState.NOT_INSTALLED -> "Cline CLI is not installed"
            ClineState.NOT_CONFIGURED -> "Sign in or configure provider"
            else -> "Cline is unavailable"
        },
        message = if (state == ClineState.CHECKING) waitingMessage else entry.detail ?: state.label,
        statusColor = entry.color,
        actionLabel = entry.action?.label,
        onAction = { entry.action?.onClick?.invoke() },
        secondaryLabel = if (state == ClineState.CHECKING) null else secondaryLabel,
        onSecondary = onSecondary
    )
}
