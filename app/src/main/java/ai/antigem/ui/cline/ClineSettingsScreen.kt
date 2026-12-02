package ai.antigem.ui.cline

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.cline.ClineChatBackend
import ai.antigem.data.agent.cline.ClinePreferences
import ai.antigem.data.agent.cline.ClineState
import ai.antigem.ui.claude.ClaudeCard
import ai.antigem.ui.components.ClineAccent
import ai.antigem.ui.settings.SettingsRowItem
import ai.antigem.ui.settings.SettingsRowList

enum class ClineSettingsPage(val title: String, val subtitle: String) {
    ACCOUNT("Account & CLI", "Install Cline CLI, sign in, or add API key"),
    MODE("Mode & Approvals", "Plan/Act mode and tool approvals")
}

@Composable
fun ClineSettingsGroup(backend: ClineChatBackend, cardBg: Color, onOpen: (ClineSettingsPage) -> Unit) {
    val state by backend.state.collectAsState()
    val cfg by backend.config.collectAsState()
    val mode by backend.mode.collectAsState()
    val autoApprove by backend.autoApprove.collectAsState()

    LaunchedEffect(Unit) {
        backend.refreshStatus()
    }

    val ready = state == ClineState.READY
    val acctValue = when {
        ready && !cfg?.last_used_provider.isNullOrBlank() -> "${cfg?.last_used_provider} · Ready"
        else -> state.label
    }
    SettingsRowList(
        cardBg = cardBg,
        groups = listOf(
            listOf(
                SettingsRowItem(
                    Icons.Outlined.AccountCircle,
                    ClineAccent,
                    ClineSettingsPage.ACCOUNT.title,
                    acctValue,
                    if (ready) ClineAccent else MaterialTheme.colorScheme.error
                ) { onOpen(ClineSettingsPage.ACCOUNT) },
                SettingsRowItem(
                    Icons.Outlined.Tune,
                    ClineAccent,
                    ClineSettingsPage.MODE.title,
                    "${if (mode == ClinePreferences.MODE_PLAN) "Plan" else "Act"} · ${if (autoApprove) "Auto" else "Ask"}"
                ) { onOpen(ClineSettingsPage.MODE) }
            )
        )
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ClineSettingsScreen(
    backend: ClineChatBackend,
    page: ClineSettingsPage = ClineSettingsPage.ACCOUNT
) {
    val state by backend.state.collectAsState()
    val status by backend.status.collectAsState()
    val cfg by backend.config.collectAsState()
    val job by backend.cliJob.collectAsState()
    val oauth by backend.oauth.collectAsState()
    val mode by backend.mode.collectAsState()
    val autoApprove by backend.autoApprove.collectAsState()
    val context = LocalContext.current

    fun openBrowser(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            ai.antigem.ui.components.AppToastHelper.showToast("Could not open browser", ai.antigem.ui.components.ChatToastType.ERROR)
        }
    }

    fun copyAndOpen(code: String, url: String) {
        if (code.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Cline OAuth code", code))
            ai.antigem.ui.components.AppToastHelper.showToast("Code $code copied", ai.antigem.ui.components.ChatToastType.INFO)
        }
        openBrowser(url)
    }

    LaunchedEffect(Unit) {
        backend.refreshStatus()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when (page) {
            ClineSettingsPage.ACCOUNT -> {
                ClaudeCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Cline CLI", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            val ver = status?.version?.takeIf { it.isNotBlank() }
                            Text(
                                text = when {
                                    status?.installed == true -> "Installed${ver?.let { " (v$it)" }.orEmpty()} · ${if (status?.running == true) "ACP running" else "Idle"}"
                                    else -> state.label
                                },
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            status?.binary?.takeIf { it.isNotBlank() }?.let { bin ->
                                Text(bin, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = { backend.refreshStatus() }) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Refresh")
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val runningJob = job?.running == true
                        Button(
                            onClick = { if (status?.installed == true) backend.updateCli() else backend.installCli() },
                            enabled = !runningJob,
                            colors = ButtonDefaults.buttonColors(containerColor = ClineAccent, contentColor = Color.White)
                        ) {
                            if (runningJob) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                            } else {
                                Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(if (status?.installed == true) "Update CLI" else "Install CLI", fontSize = 12.5.sp)
                        }
                    }

                    if (job != null) {
                        Spacer(Modifier.height(10.dp))
                        if (job?.running == true) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = ClineAccent)
                            Spacer(Modifier.height(6.dp))
                        }
                        if (!job?.log.isNullOrBlank()) {
                            Text(
                                text = job!!.log.trim(),
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                                    .padding(8.dp)
                            )
                        }
                    }
                }

                // Cline OAuth sign-in card (Cline / ClinePass / ChatGPT Subscription)
                ClaudeCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.AccountCircle, contentDescription = null, tint = ClineAccent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Sign In (OAuth)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(6.dp))
                    val activeOAuth = oauth
                    when {
                        activeOAuth?.running == true -> {
                            if (activeOAuth.user_code.isNotBlank()) {
                                Text(
                                    text = "Copy this code and approve login in your browser:",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                SelectionContainer {
                                    Text(
                                        text = activeOAuth.user_code,
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = ClineAccent,
                                        modifier = Modifier.padding(vertical = 8.dp)
                                    )
                                }
                            } else if (activeOAuth.url.isNotBlank()) {
                                Text(
                                    text = "Complete sign-in in your browser, then return here.",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(8.dp))
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ClineAccent)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Starting OAuth login…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (activeOAuth.url.isNotBlank()) {
                                    Button(
                                        onClick = {
                                            if (activeOAuth.user_code.isNotBlank()) {
                                                copyAndOpen(activeOAuth.user_code, activeOAuth.url)
                                            } else {
                                                openBrowser(activeOAuth.url)
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = ClineAccent, contentColor = Color.White)
                                    ) {
                                        Text(
                                            if (activeOAuth.user_code.isNotBlank()) "Copy Code & Open Browser" else "Open Sign-In Page",
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                                TextButton(onClick = { backend.cancelOAuth() }) {
                                    Text("Cancel", fontSize = 12.sp)
                                }
                            }
                            if (activeOAuth.url.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = activeOAuth.url,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        cfg?.configured == true && cfg?.is_oauth == true -> {
                            Text(
                                text = "Signed in (${cfg?.last_used_provider?.ifBlank { "cline" }})",
                                fontSize = 12.5.sp,
                                color = ClineAccent,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { backend.logoutOAuth() }) {
                                Text("Sign Out", fontSize = 12.sp)
                            }
                        }

                        else -> {
                            Text(
                                text = "Sign in with your Cline account (no API key required).",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(8.dp))
                            val installed = status?.installed == true
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Button(
                                    onClick = { backend.startOAuth("cline") },
                                    enabled = installed,
                                    colors = ButtonDefaults.buttonColors(containerColor = ClineAccent, contentColor = Color.White)
                                ) {
                                    Text("Sign in with Cline", fontSize = 12.5.sp)
                                }
                                OutlinedButton(
                                    onClick = { backend.startOAuth("cline-pass") },
                                    enabled = installed
                                ) {
                                    Text("ClinePass", fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    onClick = { backend.startOAuth("openai-codex") },
                                    enabled = installed
                                ) {
                                    Text("ChatGPT", fontSize = 12.sp)
                                }
                            }
                            if (!activeOAuth?.error.isNullOrBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = activeOAuth!!.error,
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }

                // Provider & API key config card
                val providers = listOf("gemini", "anthropic", "openai-native", "openrouter", "openai", "deepseek", "groq")
                var selectedProvider by remember(cfg?.last_used_provider) {
                    mutableStateOf(cfg?.last_used_provider?.ifBlank { "gemini" } ?: "gemini")
                }
                var apiKey by remember { mutableStateOf("") }
                var modelId by remember(cfg?.model) { mutableStateOf(cfg?.model.orEmpty()) }
                var baseUrl by remember(cfg?.base_url) { mutableStateOf(cfg?.base_url.orEmpty()) }
                var saving by remember { mutableStateOf(false) }
                var saveMessage by remember { mutableStateOf<String?>(null) }

                ClaudeCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Key, contentDescription = null, tint = ClineAccent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Provider & API Key", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(6.dp))
                    if (cfg?.configured == true) {
                        Text(
                            text = "Active: ${cfg?.last_used_provider} (${cfg?.model?.ifBlank { "default model" }})",
                            fontSize = 12.sp,
                            color = ClineAccent
                        )
                    } else {
                        Text(
                            text = "Pick a provider and enter your API key to start using Cline.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (p in providers) {
                            FilterChip(
                                selected = selectedProvider == p,
                                onClick = { selectedProvider = p },
                                label = { Text(p, fontSize = 11.5.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                                    selectedLabelColor = ClineAccent
                                )
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = modelId,
                        onValueChange = { modelId = it },
                        label = { Text("Model ID (optional, e.g. gemini-2.5-flash)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = {
                                saving = true
                                saveMessage = null
                                backend.configureAuth(selectedProvider, apiKey, modelId, baseUrl) { res ->
                                    saving = false
                                    saveMessage = res.fold(
                                        onSuccess = { "Saved! Cline is ready." },
                                        onFailure = { it.message ?: "Failed to save" }
                                    )
                                }
                            },
                            enabled = !saving && status?.installed == true,
                            colors = ButtonDefaults.buttonColors(containerColor = ClineAccent, contentColor = Color.White)
                        ) {
                            if (saving) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color.White)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text("Save & Connect", fontSize = 12.5.sp)
                        }
                        if (saveMessage != null) {
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = saveMessage!!,
                                fontSize = 12.sp,
                                color = if (saveMessage!!.startsWith("Saved")) ClineAccent else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            ClineSettingsPage.MODE -> {
                ClaudeCard {
                    Text("Default Session Mode", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Act lets Cline edit files and run tools. Plan explores and proposes changes first.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = mode == ClinePreferences.MODE_ACT,
                            onClick = { backend.setMode(ClinePreferences.MODE_ACT) },
                            label = { Text("Act") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                                selectedLabelColor = ClineAccent
                            )
                        )
                        FilterChip(
                            selected = mode == ClinePreferences.MODE_PLAN,
                            onClick = { backend.setMode(ClinePreferences.MODE_PLAN) },
                            label = { Text("Plan") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = ClineAccent.copy(alpha = 0.16f),
                                selectedLabelColor = ClineAccent
                            )
                        )
                    }
                }

                ClaudeCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-approve tool calls", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "When off, Cline asks for permission in chat before running tools.",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = autoApprove,
                            onCheckedChange = { backend.setAutoApprove(it) }
                        )
                    }
                }
            }
        }
    }
}
