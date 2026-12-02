package ai.antigem.data.agent.cline

import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

val ClineJson = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }

class ClineUnavailableException(message: String, val disabled: Boolean = false, val outdated: Boolean = false) : Exception(message)

class ClineRpcException(message: String, val code: Int? = null, val unavailable: Boolean = false) : Exception(message)

@Serializable
data class ClineProviderSummary(
    val id: String = "",
    val model: String = "",
    val base_url: String = "",
    val has_api_key: Boolean = false,
    val is_oauth: Boolean = false,
    val updated_at: String = ""
)

@Serializable
data class ClineConfigSummary(
    val configured: Boolean = false,
    val last_used_provider: String = "",
    val model: String = "",
    val base_url: String = "",
    val has_api_key: Boolean = false,
    val is_oauth: Boolean = false,
    val providers: List<ClineProviderSummary> = emptyList()
)

@Serializable
data class ClineStatus(
    val success: Boolean = false,
    val installed: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val configured: Boolean = false,
    val binary: String? = null,
    val version: String? = null,
    val error: String? = null,
    val logs: List<String>? = null,
    val uptime_seconds: Long? = null,
    val config: ClineConfigSummary? = null
)

@Serializable
data class ClineCliJob(
    val kind: String = "",
    val running: Boolean = false,
    val exit_code: Int? = null,
    val log: String = ""
)

@Serializable
data class ClineOAuthState(
    val method: String = "",
    val running: Boolean = false,
    val url: String = "",
    val user_code: String = "",
    val completed: Boolean = false,
    val error: String = "",
    val log: String = ""
)

@Serializable
data class ClineSessionItem(
    val id: String = "",
    val sessionId: String = "",
    val title: String? = null,
    val prompt: String? = null,
    val cwd: String? = null,
    val workspace: String? = null,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    val model: String? = null,
    val modelId: String? = null,
    val provider: String? = null,
    val providerId: String? = null
) {
    val resolvedId: String get() = id.ifBlank { sessionId }
    val resolvedTitle: String get() = title?.takeIf { it.isNotBlank() }
        ?: prompt?.takeIf { it.isNotBlank() }?.lineSequence()?.firstOrNull()?.take(80)
        ?: resolvedId
}

@Serializable
private data class CliJobResponse(val success: Boolean = false, val error: String? = null, val job: ClineCliJob? = null)

@Serializable
private data class OAuthResponse(val success: Boolean = false, val error: String? = null, val oauth: ClineOAuthState? = null)

@Serializable
private data class ConfigResponse(val success: Boolean = false, val error: String? = null, val config: ClineConfigSummary? = null)

@Serializable
private data class SessionsResponse(val success: Boolean = false, val error: String? = null, val sessions: List<ClineSessionItem> = emptyList())

@Serializable
private data class SimpleResponse(val success: Boolean = false, val error: String? = null)

sealed class ClineSocketEvent {
    data object Opened : ClineSocketEvent()
    data class Frame(val frame: JsonObject) : ClineSocketEvent()
    data class Closed(val error: String?, val disabled: Boolean = false, val outdated: Boolean = false) : ClineSocketEvent()
}

/**
 * HTTP + WebSocket client for `/api/cline/...` on `agy_ide_bridge` (which manages `cline --acp`).
 */
class ClineBridgeClient(private val bridge: AgyBridgeService = AgyBridgeService.instance) {
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String) = AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/cline" + path

    private val client by lazy { bridge.client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build() }

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        val resp = client.newCall(request).execute()
        val body = resp.body?.string().orEmpty()
        if (resp.code == 404) {
            throw ClineUnavailableException("Bridge update required for Cline support", outdated = true)
        }
        if (resp.code == 503) {
            val disabled = runCatching {
                ClineJson.parseToJsonElement(body).obj()?.get("disabled")?.toString() == "true"
            }.getOrDefault(false)
            val err = runCatching { ClineJson.parseToJsonElement(body).obj()?.str("error") }.getOrNull()
            throw ClineUnavailableException(err ?: "Cline is turned off on the bridge", disabled = disabled)
        }
        if (!resp.isSuccessful && body.isBlank()) {
            throw IllegalStateException("HTTP ${resp.code}")
        }
        body
    }

    private fun post(path: String, body: JsonObject): Request =
        Request.Builder().url(url(path)).post(body.toString().toRequestBody(jsonType)).build()

    private fun get(path: String): Request =
        Request.Builder().url(url(path)).get().build()

    suspend fun status(): ClineStatus {
        val raw = execute(get("/status"))
        return ClineJson.decodeFromString<ClineStatus>(raw)
    }

    suspend fun start(): Result<Unit> = runCatching {
        val raw = execute(post("/start", buildJsonObject {}))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not start Cline")
    }

    suspend fun restart(): Result<Unit> = runCatching {
        val raw = execute(post("/restart", buildJsonObject {}))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not restart Cline")
    }

    suspend fun rpc(method: String, params: JsonElement = JsonNull, timeoutMs: Int = 120_000, notify: Boolean = false): JsonElement {
        val body = buildJsonObject {
            put("method", method)
            if (params !is JsonNull) put("params", params)
            if (timeoutMs > 0) put("timeout_ms", timeoutMs)
            if (notify) put("notify", true)
        }
        val raw = execute(post("/rpc", body))
        val obj = ClineJson.parseToJsonElement(raw).obj() ?: throw IllegalStateException("Invalid Cline response")
        val ok = obj["success"]?.toString() == "true"
        if (!ok) {
            val err = obj.str("error") ?: "Cline RPC failed"
            val code = obj["code"]?.toString()?.toIntOrNull()
            val unavailable = obj["cline_unavailable"]?.toString() == "true"
            throw ClineRpcException(err, code = code, unavailable = unavailable)
        }
        return obj["result"] ?: JsonNull
    }

    suspend fun prompt(sessionId: String, params: JsonObject) {
        val body = buildJsonObject {
            put("session_id", sessionId)
            put("params", params)
        }
        val raw = execute(post("/prompt", body))
        val obj = ClineJson.parseToJsonElement(raw).obj() ?: throw IllegalStateException("Invalid Cline prompt response")
        if (obj["success"]?.toString() != "true") {
            val err = obj.str("error") ?: "Could not start Cline prompt"
            val unavailable = obj["cline_unavailable"]?.toString() == "true"
            throw ClineRpcException(err, unavailable = unavailable)
        }
    }

    suspend fun reply(key: String, result: JsonElement? = null, error: JsonObject? = null): Result<Unit> = runCatching {
        val body = buildJsonObject {
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        val raw = execute(post("/requests/$key/reply", body))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Reply failed")
    }

    suspend fun listSessions(): List<ClineSessionItem> {
        val raw = execute(get("/sessions"))
        val res = ClineJson.decodeFromString<SessionsResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not list Cline sessions")
        return res.sessions
    }

    suspend fun deleteSession(sessionId: String): Result<Unit> = runCatching {
        val raw = execute(post("/sessions/delete", buildJsonObject { put("session_id", sessionId) }))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Delete failed")
    }

    suspend fun renameSession(sessionId: String, title: String): Result<Unit> = runCatching {
        val raw = execute(post("/sessions/rename", buildJsonObject {
            put("session_id", sessionId)
            put("title", title)
        }))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Rename failed")
    }

    suspend fun getConfig(): ClineConfigSummary {
        val raw = execute(get("/config"))
        val res = ClineJson.decodeFromString<ConfigResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not load Cline config")
        return res.config ?: ClineConfigSummary()
    }

    suspend fun configureAuth(provider: String, apiKey: String, modelId: String, baseUrl: String): Result<ClineConfigSummary> = runCatching {
        val body = buildJsonObject {
            put("provider", provider)
            if (apiKey.isNotBlank()) put("api_key", apiKey)
            if (modelId.isNotBlank()) put("model_id", modelId)
            if (baseUrl.isNotBlank()) put("base_url", baseUrl)
        }
        val raw = execute(post("/auth", body))
        val res = ClineJson.decodeFromString<ConfigResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not configure Cline auth")
        res.config ?: ClineConfigSummary()
    }

    suspend fun startOAuth(method: String): Result<ClineOAuthState?> = runCatching {
        val raw = execute(post("/oauth/start", buildJsonObject { put("method", method) }))
        val res = ClineJson.decodeFromString<OAuthResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not start Cline OAuth")
        res.oauth
    }

    suspend fun oauthStatus(): Result<ClineOAuthState?> = runCatching {
        val raw = execute(get("/oauth/status"))
        val res = ClineJson.decodeFromString<OAuthResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not read OAuth status")
        res.oauth
    }

    suspend fun cancelOAuth(): Result<Unit> = runCatching {
        val raw = execute(post("/oauth/cancel", buildJsonObject {}))
        val res = ClineJson.decodeFromString<SimpleResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Cancel failed")
    }

    suspend fun logoutOAuth(): Result<ClineConfigSummary> = runCatching {
        val raw = execute(post("/oauth/logout", buildJsonObject {}))
        val res = ClineJson.decodeFromString<ConfigResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Sign out failed")
        res.config ?: ClineConfigSummary()
    }

    suspend fun installCli(): Result<ClineCliJob?> = cliAction("/cli/install")
    suspend fun updateCli(): Result<ClineCliJob?> = cliAction("/cli/update")

    private suspend fun cliAction(path: String): Result<ClineCliJob?> = runCatching {
        val raw = execute(post(path, buildJsonObject {}))
        val res = ClineJson.decodeFromString<CliJobResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "CLI action failed")
        res.job
    }

    suspend fun cliJob(): Result<ClineCliJob?> = runCatching {
        val raw = execute(get("/cli/job"))
        val res = ClineJson.decodeFromString<CliJobResponse>(raw)
        if (!res.success) throw IllegalStateException(res.error ?: "Could not read CLI job")
        res.job
    }

    fun events(since: Long? = null): Flow<ClineSocketEvent> = callbackFlow {
        val qs = if (since != null && since >= 0) "?since=$since" else ""
        val wsUrl = url("/ws$qs")
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val req = Request.Builder().url(wsUrl).build()
        val ws = bridge.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(ClineSocketEvent.Opened)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { ClineJson.parseToJsonElement(text).obj() }.getOrNull() ?: return
                trySend(ClineSocketEvent.Frame(obj))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val disabled = code == 503
                val outdated = code == 404
                trySend(ClineSocketEvent.Closed(t.message, disabled = disabled, outdated = outdated))
                close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                trySend(ClineSocketEvent.Closed(reason.ifBlank { null }))
                close()
            }
        })
        awaitClose { ws.cancel() }
    }.buffer(Channel.UNLIMITED)
}
