package ai.antigem.data.agent.cline

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.claude.isBridgeUnreachable
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.arr
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.files.AttachedFiles
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

enum class ClineState(val label: String) {
    CHECKING("Checking…"),
    READY("Ready"),
    NOT_CONFIGURED("Sign in or add API key"),
    NOT_INSTALLED("Not installed"),
    DISABLED("Turned off"),
    OUTDATED("Server update needed"),
    OFFLINE("Server offline"),
    ERROR("Error");

    val isBlocking: Boolean
        get() = this == NOT_INSTALLED || this == DISABLED || this == OUTDATED || this == OFFLINE || this == NOT_CONFIGURED
}

data class ClinePermissionOption(
    val optionId: String,
    val name: String,
    val kind: String
)

data class ClinePendingPermission(
    val key: String,
    val sessionId: String?,
    val toolCallId: String,
    val title: String,
    val kind: String,
    val rawInput: String,
    val options: List<ClinePermissionOption>
)

/**
 * Cline chat backend powered by `cline --acp` via `agy_ide_bridge` (`/api/cline/...`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClineChatBackend(
    private val application: Application,
    private val backendScope: CoroutineScope,
    private val store: ChatSessionStore,
    val prefs: ClinePreferences,
    val client: ClineBridgeClient = ClineBridgeClient(),
    private val rememberChoices: Boolean = true
) : AgentChatBackend {

    override val kind = AgentKind.CLINE

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    override val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    override val currentConversation: StateFlow<Conversation?> = store.currentConversation.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _conversationError = MutableStateFlow<String?>(null)
    override val conversationError: StateFlow<String?> = _conversationError.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    override val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _isLoadingConversation = MutableStateFlow(false)
    override val isLoadingConversation: StateFlow<Boolean> = _isLoadingConversation.asStateFlow()

    val isCurrentChatActivelyRunning: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _state = MutableStateFlow(ClineState.CHECKING)
    val state: StateFlow<ClineState> = _state.asStateFlow()

    private val _status = MutableStateFlow<ClineStatus?>(null)
    val status: StateFlow<ClineStatus?> = _status.asStateFlow()

    private val _config = MutableStateFlow<ClineConfigSummary?>(null)
    val config: StateFlow<ClineConfigSummary?> = _config.asStateFlow()

    private val _availableModels = MutableStateFlow<List<AiModel>>(emptyList())
    val availableModels: StateFlow<List<AiModel>> = _availableModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(prefs.model.value)
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    val mode: StateFlow<String> = prefs.mode
    val autoApprove: StateFlow<Boolean> = prefs.autoApprove

    private val _pendingPermissions = MutableStateFlow<List<ClinePendingPermission>>(emptyList())
    val pendingPermissions: StateFlow<List<ClinePendingPermission>> = _pendingPermissions.asStateFlow()

    private val _cliJob = MutableStateFlow<ClineCliJob?>(null)
    val cliJob: StateFlow<ClineCliJob?> = _cliJob.asStateFlow()

    private val _oauth = MutableStateFlow<ClineOAuthState?>(null)
    val oauth: StateFlow<ClineOAuthState?> = _oauth.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    var onTurnFinished: () -> Unit = {}

    private val worker = Dispatchers.Default.limitedParallelism(1)
    private var transcript = ClineTranscript()
    private val createdOnServer = HashSet<String>()
    private val allPending = LinkedHashMap<String, ClinePendingPermission>()
    private var runningSessionId: String? = null
    private var wsJob: Job? = null
    private var cliPollJob: Job? = null
    private var oauthPollJob: Job? = null
    private var nextSeq: Long? = null
    @Volatile private var started = false
    @Volatile private var wantedId: String? = null

    fun start() {
        if (started) return
        started = true
        refreshStatus()
        startEventsLoop()
    }

    fun stop() {
        started = false
        wsJob?.cancel()
        wsJob = null
        cliPollJob?.cancel()
        cliPollJob = null
        oauthPollJob?.cancel()
        oauthPollJob = null
        detach()
    }

    fun detach() {
        wantedId = null
        _isStreaming.value = false
        _isLoadingConversation.value = false
        _pendingPermissions.value = emptyList()
    }

    suspend fun loadMessages(id: String): List<ChatMessage> {
        if (id == transcript.sessionId && _messages.value.isNotEmpty()) return _messages.value
        return emptyList()
    }

    fun setArchived(id: String, archived: Boolean) {
        _conversations.value = _conversations.value.map { if (it.id == id) it.copy(archived = archived) else it }
    }

    private fun startEventsLoop() {
        wsJob?.cancel()
        wsJob = backendScope.launch(worker) {
            while (isActive && started) {
                var closedDisabled = false
                var closedOutdated = false
                try {
                    client.events(nextSeq).collect { ev ->
                        when (ev) {
                            is ClineSocketEvent.Opened -> Unit
                            is ClineSocketEvent.Frame -> handleFrame(ev.frame)
                            is ClineSocketEvent.Closed -> {
                                closedDisabled = ev.disabled
                                closedOutdated = ev.outdated
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Cline WS error: ${e.message}")
                }
                if (closedDisabled) {
                    _state.value = ClineState.DISABLED
                    delay(10_000)
                } else if (closedOutdated) {
                    _state.value = ClineState.OUTDATED
                    delay(15_000)
                } else {
                    delay(3_000)
                }
            }
        }
    }

    private fun handleFrame(frame: JsonObject) {
        when (frame.str("type")) {
            "bridge_state" -> {
                val st = frame.o("state") ?: return
                nextSeq = st["next_seq"]?.toString()?.toLongOrNull() ?: nextSeq
                allPending.clear()
                st.a("pending")?.forEach { el ->
                    el.obj()?.let { addPendingRequest(it) }
                }
                syncPendingForCurrent()
                if (frame.str("event") == "exited" && runningSessionId != null) {
                    runningSessionId = null
                    transcript.finishTurn(frame.str("error").orEmpty().ifBlank { "Cline ACP process exited" })
                    publishMessages()
                }
            }

            "bridge_line" -> {
                val seq = frame["seq"]?.toString()?.toLongOrNull()
                if (seq != null) nextSeq = seq + 1
                val key = frame.str("key")
                val data = frame.o("data") ?: return
                val method = data.str("method") ?: return
                val params = data.o("params") ?: return
                if (key != null && method == "session/request_permission") {
                    addPendingPermission(key, params)
                    syncPendingForCurrent()
                    return
                }
                if (method == "session/update") {
                    val sid = params.str("sessionId")
                    if (sid == null || sid != transcript.sessionId) return
                    val update = params.o("update") ?: return
                    when (update.str("sessionUpdate")) {
                        "current_mode_update" -> update.str("currentModeId")?.let { if (rememberChoices) prefs.setMode(it) }
                        "config_option_update" -> parseConfigOptions(update.a("configOptions"))
                        else -> {
                            transcript.applySessionUpdate(update)
                            publishMessages()
                        }
                    }
                }
            }

            "bridge_prompt_result" -> {
                val sid = frame.str("session_id")
                if (sid != null && sid == runningSessionId) {
                    runningSessionId = null
                }
                if (sid == transcript.sessionId) {
                    val err = frame.str("error")
                    transcript.finishTurn(err)
                    publishMessages()
                    setConversationRunning(sid, false)
                    onTurnFinished()
                }
                refreshConversations()
            }

            "bridge_oauth" -> {
                val raw = frame["oauth"] ?: return
                val st = runCatching {
                    ClineJson.decodeFromJsonElement(ClineOAuthState.serializer(), raw)
                }.getOrNull() ?: return
                _oauth.value = st
                if (!st.running && st.completed) {
                    oauthPollJob?.cancel()
                    _toasts.tryEmit("Signed in to Cline (${st.method})")
                    refreshStatus()
                } else if (!st.running && st.error.isNotBlank()) {
                    oauthPollJob?.cancel()
                }
            }
        }
    }

    private fun addPendingRequest(req: JsonObject) {
        val key = req.str("key") ?: return
        val params = req.o("params") ?: return
        addPendingPermission(key, params)
    }

    private fun addPendingPermission(key: String, params: JsonObject) {
        val sid = params.str("sessionId")
        val tc = params.o("toolCall")
        val toolCallId = tc?.str("toolCallId") ?: key
        val title = tc?.str("title") ?: "Allow tool call?"
        val kind = tc?.str("kind") ?: "other"
        val rawInput = tc?.get("rawInput")?.toString().orEmpty()
        val opts = params.a("options")?.mapNotNull { el ->
            val o = el.obj() ?: return@mapNotNull null
            val oid = o.str("optionId") ?: return@mapNotNull null
            ClinePermissionOption(
                optionId = oid,
                name = o.str("name") ?: oid,
                kind = o.str("kind") ?: oid
            )
        } ?: listOf(
            ClinePermissionOption("allow_once", "Allow once", "allow_once"),
            ClinePermissionOption("allow_always", "Allow always", "allow_always"),
            ClinePermissionOption("reject_once", "Reject", "reject_once")
        )
        allPending[key] = ClinePendingPermission(key, sid, toolCallId, title, kind, rawInput, opts)
    }

    private fun syncPendingForCurrent() {
        val cur = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }?.id
        _pendingPermissions.value = if (cur == null) emptyList() else allPending.values.filter { it.sessionId == null || it.sessionId == cur }
    }

    fun refreshStatus() {
        backendScope.launch(worker) {
            try {
                val st = client.status()
                _status.value = st
                _config.value = st.config
                if (st.config != null) {
                    if (st.config.last_used_provider.isNotBlank() && prefs.provider.value.isBlank()) {
                        prefs.setProvider(st.config.last_used_provider)
                    }
                    if (st.config.model.isNotBlank() && _selectedModelId.value.isBlank()) {
                        _selectedModelId.value = st.config.model
                    }
                }
                _state.value = when {
                    !st.installed -> ClineState.NOT_INSTALLED
                    !st.configured -> ClineState.NOT_CONFIGURED
                    else -> ClineState.READY
                }
                if (st.installed) {
                    _oauth.value = client.oauthStatus().getOrNull()
                    if (_oauth.value?.running == true) {
                        pollOAuth()
                    }
                    loadSessionsInternal()
                }
            } catch (e: ClineUnavailableException) {
                _state.value = when {
                    e.disabled -> ClineState.DISABLED
                    e.outdated -> ClineState.OUTDATED
                    else -> ClineState.ERROR
                }
            } catch (e: Exception) {
                _state.value = if (e.isBridgeUnreachable()) ClineState.OFFLINE else ClineState.ERROR
            }
        }
    }

    fun refreshConversations() {
        backendScope.launch(worker) {
            loadSessionsInternal()
        }
    }

    private suspend fun loadSessionsInternal() {
        val items = runCatching { client.listSessions() }.getOrElse { return }
        val mapped = items.mapNotNull { item ->
            val sid = item.resolvedId
            if (sid.isBlank()) return@mapNotNull null
            createdOnServer.add(sid)
            Conversation(
                id = sid,
                sessionId = sid,
                title = item.resolvedTitle,
                modelId = item.modelId ?: item.model.orEmpty(),
                createdAt = item.createdAt ?: System.currentTimeMillis(),
                updatedAt = item.updatedAt ?: item.createdAt ?: System.currentTimeMillis(),
                workspaceUri = item.cwd ?: item.workspace.orEmpty(),
                agent = AgentKind.CLINE,
                isRunning = (sid == runningSessionId)
            )
        }
        val cur = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }
        val merged = if (cur != null && mapped.none { it.id == cur.id }) {
            listOf(cur) + mapped
        } else {
            mapped
        }
        _conversations.value = merged
    }

    override fun startNewChat() {
        val draftId = "cline_draft_${UUID.randomUUID()}"
        wantedId = draftId
        backendScope.launch(worker) {
            if (wantedId != draftId) return@launch
            val conv = Conversation(
                id = draftId,
                sessionId = draftId,
                title = "New Chat",
                modelId = _selectedModelId.value,
                agent = AgentKind.CLINE
            )
            transcript.reset(draftId)
            transcript.modelId = _selectedModelId.value.takeIf { it.isNotBlank() }
            store.currentConversation.value = conv
            _conversationError.value = null
            _isLoadingConversation.value = false
            _isStreaming.value = false
            _messages.value = emptyList()
            store.messages.value = emptyList()
            syncPendingForCurrent()
            if (_conversations.value.none { it.id == draftId }) {
                _conversations.value = listOf(conv) + _conversations.value
            }
        }
    }

    override fun selectConversation(id: String) {
        wantedId = id
        backendScope.launch(worker) {
            if (wantedId != id) return@launch
            val existing = _conversations.value.firstOrNull { it.id == id }
                ?: Conversation(id = id, sessionId = id, title = "Cline Chat", agent = AgentKind.CLINE)
            store.currentConversation.value = existing
            _conversationError.value = null
            syncPendingForCurrent()

            if (id !in createdOnServer) {
                transcript.reset(id)
                publishMessages()
                return@launch
            }

            _isLoadingConversation.value = true
            try {
                transcript.reset(id)
                transcript.beginHistoryReplay()
                val cwd = existing.workspaceUri.ifBlank { "/data/user/0/ai.antigem/files/home" }
                val res = client.rpc(
                    "session/load",
                    buildJsonObject {
                        put("sessionId", id)
                        put("cwd", cwd)
                        put("mcpServers", JsonArray(emptyList()))
                    }
                ).obj()
                transcript.finishHistoryReplay()
                res?.let { applySessionMetadata(it) }
                if (wantedId == id) {
                    publishMessages()
                }
            } catch (e: Exception) {
                transcript.finishHistoryReplay()
                if (wantedId == id) {
                    _conversationError.value = e.message ?: "Failed to load Cline session"
                }
            } finally {
                if (wantedId == id) {
                    _isLoadingConversation.value = false
                }
            }
        }
    }

    override fun sendMessage(content: String) {
        sendMessage(content, store.attachments.value)
    }

    fun sendMessage(content: String, attachments: List<ChatAttachment>) {
        val text = content.trim()
        if (text.isBlank() && attachments.isEmpty()) return
        backendScope.launch(worker) {
            val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE } ?: run {
                val id = "cline_draft_${UUID.randomUUID()}"
                Conversation(id = id, sessionId = id, title = text.take(40).ifBlank { "Cline Chat" }, agent = AgentKind.CLINE)
            }
            var sid = current.id
            _conversationError.value = null

            try {
                if (sid !in createdOnServer) {
                    val cwd = current.workspaceUri.ifBlank { "/data/user/0/ai.antigem/files/home" }
                    val res = client.rpc(
                        "session/new",
                        buildJsonObject {
                            put("cwd", cwd)
                            put("mcpServers", JsonArray(emptyList()))
                        }
                    ).obj() ?: throw IllegalStateException("Empty session/new response")
                    val realId = res.str("sessionId") ?: throw IllegalStateException("Missing sessionId")
                    createdOnServer.add(realId)
                    applySessionMetadata(res)
                    val updatedConv = current.copy(
                        id = realId,
                        sessionId = realId,
                        title = if (current.title == "New Chat") text.lineSequence().firstOrNull()?.take(60) ?: "Cline Chat" else current.title,
                        modelId = _selectedModelId.value
                    )
                    _conversations.value = listOf(updatedConv) + _conversations.value.filterNot { it.id == current.id || it.id == realId }
                    store.currentConversation.value = updatedConv
                    if (wantedId == current.id) wantedId = realId
                    sid = realId
                    transcript.sessionId = realId
                }

                // Apply desired mode / model / auto-approve to the live session before prompting.
                syncSessionSettings(sid)

                val refs = AttachedFiles.refsOf(attachments)
                val fullText = buildString {
                    append(text)
                    if (refs.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(AttachedFiles.block(refs))
                    }
                }
                val promptBlocks = buildJsonArray {
                    if (fullText.isNotBlank()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", fullText)
                        })
                    }
                    for (att in attachments) {
                        if (att.isImage && !att.base64.isNullOrBlank()) {
                            add(buildJsonObject {
                                put("type", "image")
                                put("data", att.base64)
                                put("mimeType", att.mimeType ?: "image/jpeg")
                            })
                        }
                    }
                }

                transcript.modelId = _selectedModelId.value.takeIf { it.isNotBlank() }
                transcript.startLocalUserTurn(text, attachments)
                runningSessionId = sid
                setConversationRunning(sid, true)
                publishMessages()

                client.prompt(
                    sid,
                    buildJsonObject {
                        put("sessionId", sid)
                        put("prompt", promptBlocks)
                    }
                )
            } catch (e: Exception) {
                runningSessionId = null
                setConversationRunning(sid, false)
                transcript.finishTurn(e.message ?: "Failed to send message")
                _conversationError.value = e.message
                publishMessages()
            }
        }
    }

    private suspend fun syncSessionSettings(sid: String) {
        runCatching {
            client.rpc("session/set_mode", buildJsonObject {
                put("sessionId", sid)
                put("modeId", prefs.mode.value)
            })
        }
        val model = _selectedModelId.value
        if (model.isNotBlank()) {
            runCatching {
                client.rpc("session/set_model", buildJsonObject {
                    put("sessionId", sid)
                    put("modelId", model)
                })
            }
        }
        runCatching {
            client.rpc("session/set_config_option", buildJsonObject {
                put("sessionId", sid)
                put("configId", "auto-approve")
                put("value", prefs.autoApprove.value)
            })
        }
    }

    private fun applySessionMetadata(res: JsonObject) {
        val modelsObj = res.o("models")
        val modelsList = modelsObj?.a("availableModels")?.mapNotNull { el ->
            val m = el.obj() ?: return@mapNotNull null
            val id = m.str("modelId") ?: return@mapNotNull null
            val name = m.str("name") ?: id
            val family = when {
                id.contains("claude", ignoreCase = true) || name.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
                id.contains("gemini", ignoreCase = true) || name.contains("gemini", ignoreCase = true) -> ModelFamily.GEMINI
                else -> ModelFamily.OTHER
            }
            AiModel(id = id, displayName = name, family = family, description = m.str("description").orEmpty())
        }.orEmpty()
        if (modelsList.isNotEmpty()) {
            _availableModels.value = modelsList
        }
        val activeModel = modelsObj?.str("currentModelId")
        if (!activeModel.isNullOrBlank() && _selectedModelId.value.isBlank()) {
            _selectedModelId.value = activeModel
            if (rememberChoices) prefs.setModel(activeModel)
        }
        parseConfigOptions(res.a("configOptions"))
    }

    private fun parseConfigOptions(arr: JsonArray?) {
        arr ?: return
        for (el in arr) {
            val opt = el.obj() ?: continue
            if (opt.str("id") == "model") {
                val opts = opt.a("options")?.mapNotNull { item ->
                    val o = item.obj() ?: return@mapNotNull null
                    val id = o.str("value") ?: return@mapNotNull null
                    val name = o.str("name") ?: id
                    AiModel(id = id, displayName = name)
                }.orEmpty()
                if (opts.isNotEmpty()) _availableModels.value = opts
            }
        }
    }

    override fun stopStreaming() {
        val sid = runningSessionId ?: store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }?.id ?: return
        backendScope.launch(worker) {
            runCatching {
                client.rpc(
                    "session/cancel",
                    buildJsonObject { put("sessionId", sid) },
                    notify = true
                )
            }
            runningSessionId = null
            setConversationRunning(sid, false)
            transcript.finishTurn()
            publishMessages()
        }
    }

    override fun deleteConversation(id: String) {
        backendScope.launch(worker) {
            if (id in createdOnServer) {
                client.deleteSession(id)
                createdOnServer.remove(id)
            }
            _conversations.value = _conversations.value.filterNot { it.id == id }
            if (store.currentConversation.value?.id == id) {
                store.currentConversation.value = null
                _messages.value = emptyList()
                store.messages.value = emptyList()
            }
        }
    }

    fun renameConversation(id: String, title: String) {
        backendScope.launch(worker) {
            if (id in createdOnServer) {
                client.renameSession(id, title)
            }
            _conversations.value = _conversations.value.map { if (it.id == id) it.copy(title = title) else it }
            val cur = store.currentConversation.value
            if (cur?.id == id) {
                store.currentConversation.value = cur.copy(title = title)
            }
        }
    }

    override fun forkConversation(id: String) {
        // Cline ACP does not expose session/fork yet; start a fresh draft chat cleanly.
        startNewChat()
    }

    override fun retryConnections() {
        refreshStatus()
        if (wsJob?.isActive != true && started) {
            startEventsLoop()
        }
    }

    override fun onAppForegrounded() {
        if (started) {
            refreshStatus()
        }
    }

    fun setMode(newMode: String) {
        prefs.setMode(newMode)
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }?.id ?: return
        if (sid !in createdOnServer) return
        backendScope.launch(worker) {
            runCatching {
                client.rpc("session/set_mode", buildJsonObject {
                    put("sessionId", sid)
                    put("modeId", prefs.mode.value)
                })
            }
        }
    }

    fun setModel(modelId: String) {
        _selectedModelId.value = modelId
        transcript.modelId = modelId.takeIf { it.isNotBlank() }
        if (rememberChoices) prefs.setModel(modelId)
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }?.id ?: return
        if (sid !in createdOnServer) return
        backendScope.launch(worker) {
            runCatching {
                client.rpc("session/set_model", buildJsonObject {
                    put("sessionId", sid)
                    put("modelId", modelId)
                })
            }
        }
    }

    fun setAutoApprove(enabled: Boolean) {
        prefs.setAutoApprove(enabled)
        val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLINE }?.id ?: return
        if (sid !in createdOnServer) return
        backendScope.launch(worker) {
            runCatching {
                client.rpc("session/set_config_option", buildJsonObject {
                    put("sessionId", sid)
                    put("configId", "auto-approve")
                    put("value", enabled)
                })
            }
        }
    }

    fun answerPermission(key: String, optionId: String) {
        backendScope.launch(worker) {
            val result = buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", optionId)
                })
            }
            client.reply(key, result = result).onSuccess {
                allPending.remove(key)
                syncPendingForCurrent()
            }.onFailure { err ->
                _toasts.tryEmit(err.message ?: "Could not send permission reply")
            }
        }
    }

    fun configureAuth(provider: String, apiKey: String, modelId: String, baseUrl: String, onDone: (Result<ClineConfigSummary>) -> Unit = {}) {
        backendScope.launch(worker) {
            val res = client.configureAuth(provider, apiKey, modelId, baseUrl)
            res.onSuccess { cfg ->
                _config.value = cfg
                if (modelId.isNotBlank()) {
                    _selectedModelId.value = modelId
                    if (rememberChoices) prefs.setModel(modelId)
                }
                if (provider.isNotBlank()) prefs.setProvider(provider)
                _state.value = if (cfg.configured) ClineState.READY else ClineState.NOT_CONFIGURED
            }
            onDone(res)
            refreshStatus()
        }
    }

    fun startOAuth(method: String = "cline") {
        backendScope.launch(worker) {
            _oauth.value = ClineOAuthState(method = method, running = true)
            client.startOAuth(method).onSuccess { st ->
                if (st != null) _oauth.value = st
                if (st == null || st.running) {
                    pollOAuth()
                } else if (st.completed) {
                    _toasts.tryEmit("Signed in to Cline (${st.method})")
                    refreshStatus()
                }
            }.onFailure { err ->
                _oauth.value = ClineOAuthState(method = method, running = false, error = err.message ?: "Failed to start login")
                _toasts.tryEmit(err.message ?: "Failed to start Cline login")
            }
        }
    }

    fun cancelOAuth() {
        oauthPollJob?.cancel()
        oauthPollJob = null
        backendScope.launch(worker) {
            client.cancelOAuth()
            _oauth.value = null
            refreshStatus()
        }
    }

    fun logoutOAuth() {
        oauthPollJob?.cancel()
        oauthPollJob = null
        backendScope.launch(worker) {
            client.logoutOAuth().onSuccess { cfg ->
                _config.value = cfg
                _oauth.value = null
                _state.value = if (cfg.configured) ClineState.READY else ClineState.NOT_CONFIGURED
                _toasts.tryEmit("Signed out of Cline")
            }.onFailure { err ->
                _toasts.tryEmit(err.message ?: "Failed to sign out")
            }
            refreshStatus()
        }
    }

    private fun pollOAuth() {
        oauthPollJob?.cancel()
        oauthPollJob = backendScope.launch(worker) {
            while (isActive) {
                delay(1200)
                val st = client.oauthStatus().getOrNull() ?: break
                _oauth.value = st
                if (!st.running) {
                    if (st.completed) {
                        _toasts.tryEmit("Signed in to Cline (${st.method})")
                        refreshStatus()
                    }
                    break
                }
            }
        }
    }

    fun installCli() { startCliJob(update = false) }
    fun updateCli() { startCliJob(update = true) }

    private fun startCliJob(update: Boolean) {
        backendScope.launch(worker) {
            val res = if (update) client.updateCli() else client.installCli()
            res.onSuccess { job ->
                _cliJob.value = job
                pollCliJob()
            }.onFailure { err ->
                _toasts.tryEmit(err.message ?: "Failed to start Cline CLI install")
            }
        }
    }

    private fun pollCliJob() {
        cliPollJob?.cancel()
        cliPollJob = backendScope.launch(worker) {
            while (isActive) {
                delay(1500)
                val job = client.cliJob().getOrNull() ?: break
                _cliJob.value = job
                if (!job.running) {
                    refreshStatus()
                    break
                }
            }
        }
    }

    private fun setConversationRunning(id: String, isRunning: Boolean) {
        _conversations.value = _conversations.value.map {
            if (it.id == id) it.copy(isRunning = isRunning) else it
        }
        val cur = store.currentConversation.value
        if (cur?.id == id) {
            store.currentConversation.value = cur.copy(isRunning = isRunning)
        }
    }

    private fun publishMessages() {
        val cur = store.currentConversation.value
        if (cur?.agent != AgentKind.CLINE || cur.id != transcript.sessionId) return
        val msgs = transcript.toMessages()
        _messages.value = msgs
        store.messages.value = msgs
        _isStreaming.value = transcript.isTurnActive
    }

    companion object {
        private const val TAG = "ClineChatBackend"
    }
}
