package ai.antigem.data.agent.cline

import ai.antigem.data.agent.opencode.arr
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Folds Cline ACP `session/update` notifications (both from `session/load` replay and live turns)
 * into a sequence of [ChatMessage]s for the shared AntiGem chat UI.
 */
class ClineTranscript(var sessionId: String = "") {

    sealed class Entry {
        class User(
            val id: String,
            val text: String,
            val attachments: List<ChatAttachment>,
            val createdAt: Long
        ) : Entry()

        class Assistant(val id: String, val createdAt: Long) : Entry() {
            val text = StringBuilder()
            val thought = StringBuilder()
            val tools = LinkedHashMap<String, ToolState>()
            var streaming = false
            var modelId: String? = null
            var error: String? = null
        }
    }

    class ToolState(val id: String) {
        var title: String = "Tool"
        var kind: String = "other"
        var status: String = "RUNNING"
        var input: String = ""
        var output: String = ""
        var filePath: String? = null
    }

    private val entries = mutableListOf<Entry>()
    private var activeAssistant: Entry.Assistant? = null
    private var turnActive = false
    private var lastLoadedReplay = false
    var modelId: String? = null

    val isTurnActive: Boolean get() = turnActive
    val isEmpty: Boolean get() = entries.isEmpty()

    fun reset(newSessionId: String) {
        sessionId = newSessionId
        entries.clear()
        activeAssistant = null
        turnActive = false
        lastLoadedReplay = false
    }

    fun startLocalUserTurn(text: String, attachments: List<ChatAttachment> = emptyList()) {
        activeAssistant = null
        entries.add(
            Entry.User(
                id = "u_${entries.size}_${System.currentTimeMillis()}",
                text = text,
                attachments = attachments,
                createdAt = System.currentTimeMillis()
            )
        )
        val assistant = Entry.Assistant(
            id = "a_${entries.size}_${System.currentTimeMillis()}",
            createdAt = System.currentTimeMillis()
        ).apply {
            streaming = true
            modelId = this@ClineTranscript.modelId
        }
        entries.add(assistant)
        activeAssistant = assistant
        turnActive = true
    }

    fun beginHistoryReplay() {
        entries.clear()
        activeAssistant = null
        lastLoadedReplay = true
    }

    fun finishHistoryReplay() {
        lastLoadedReplay = false
        activeAssistant?.streaming = false
        activeAssistant = null
    }

    fun finishTurn(errorText: String? = null) {
        turnActive = false
        val current = activeAssistant
        if (current != null) {
            current.streaming = false
            if (!errorText.isNullOrBlank()) {
                current.error = errorText
            }
        } else if (!errorText.isNullOrBlank()) {
            entries.add(
                Entry.Assistant("err_${System.currentTimeMillis()}", System.currentTimeMillis()).apply {
                    error = errorText
                }
            )
        }
        activeAssistant = null
    }

    private fun ensureAssistant(): Entry.Assistant {
        activeAssistant?.let { return it }
        val last = entries.lastOrNull() as? Entry.Assistant
        if (last != null && (lastLoadedReplay || last.streaming)) {
            activeAssistant = last
            return last
        }
        val created = Entry.Assistant(
            id = "a_${entries.size}_${System.currentTimeMillis()}",
            createdAt = System.currentTimeMillis()
        ).apply {
            streaming = !lastLoadedReplay && turnActive
            modelId = this@ClineTranscript.modelId
        }
        entries.add(created)
        activeAssistant = created
        return created
    }

    fun applySessionUpdate(update: JsonObject) {
        val kind = update.str("sessionUpdate") ?: return
        when (kind) {
            "user_message_chunk" -> {
                // During live turns we already added the user message locally; only fold user chunks during history replay.
                if (!lastLoadedReplay && entries.any { it is Entry.User }) return
                val text = extractChunkText(update.o("content")) ?: return
                val prev = entries.lastOrNull()
                if (prev is Entry.User) {
                    entries[entries.lastIndex] = Entry.User(prev.id, prev.text + text, prev.attachments, prev.createdAt)
                } else {
                    activeAssistant = null
                    entries.add(Entry.User("u_${entries.size}", text, emptyList(), System.currentTimeMillis()))
                }
            }

            "agent_message_chunk" -> {
                val text = extractChunkText(update.o("content")) ?: return
                val a = ensureAssistant()
                a.text.append(text)
            }

            "agent_thought_chunk" -> {
                val text = extractChunkText(update.o("content")) ?: return
                val a = ensureAssistant()
                a.thought.append(text)
            }

            "tool_call" -> {
                val toolId = update.str("toolCallId") ?: return
                val a = ensureAssistant()
                val tool = a.tools.getOrPut(toolId) { ToolState(toolId) }
                update.str("title")?.let { tool.title = it }
                update.str("kind")?.let { tool.kind = it }
                update.str("status")?.let { tool.status = mapToolStatus(it) }
                update["rawInput"]?.let { tool.input = formatPayload(it) }
                tool.filePath = extractFilePath(update["rawInput"]) ?: tool.filePath
            }

            "tool_call_update" -> {
                val toolId = update.str("toolCallId") ?: return
                val a = ensureAssistant()
                val tool = a.tools.getOrPut(toolId) { ToolState(toolId) }
                update.str("title")?.let { tool.title = it }
                update.str("kind")?.let { tool.kind = it }
                update.str("status")?.let { tool.status = mapToolStatus(it) }
                update["rawInput"]?.let {
                    tool.input = formatPayload(it)
                    tool.filePath = extractFilePath(it) ?: tool.filePath
                }
                update["rawOutput"]?.let { tool.output = formatPayload(it) }
            }
        }
    }

    fun toMessages(): List<ChatMessage> {
        val out = ArrayList<ChatMessage>(entries.size)
        for (entry in entries) {
            when (entry) {
                is Entry.User -> out.add(
                    ChatMessage(
                        id = entry.id,
                        conversationId = sessionId,
                        role = MessageRole.USER,
                        content = entry.text,
                        attachments = entry.attachments,
                        createdAt = entry.createdAt
                    )
                )

                is Entry.Assistant -> {
                    val body = buildString {
                        append(entry.text)
                        if (!entry.error.isNullOrBlank()) {
                            if (isNotEmpty()) append("\n\n")
                            append("**Error:** ").append(entry.error)
                        }
                    }
                    val calls = entry.tools.values.map { t ->
                        ToolCall(
                            id = t.id,
                            name = t.title,
                            toolType = mapToolType(t.kind, t.title),
                            command = t.input.ifBlank { t.title },
                            status = t.status,
                            output = t.output,
                            filePath = t.filePath
                        )
                    }
                    out.add(
                        ChatMessage(
                            id = entry.id,
                            conversationId = sessionId,
                            role = MessageRole.ASSISTANT,
                            content = body,
                            thoughtText = entry.thought.toString().takeIf { it.isNotBlank() },
                            toolCalls = calls,
                            isStreaming = entry.streaming,
                            createdAt = entry.createdAt,
                            modelId = entry.modelId
                        )
                    )
                }
            }
        }
        return out
    }

    private fun extractChunkText(content: JsonObject?): String? {
        if (content == null) return null
        return when (content.str("type")) {
            "text" -> content.str("text")
            "image" -> "[Image]"
            else -> content.str("text")
        }
    }

    private fun mapToolStatus(acpStatus: String): String = when (acpStatus.lowercase()) {
        "completed" -> "SUCCESS"
        "failed" -> "FAILED"
        "cancelled", "canceled" -> "TERMINATED"
        else -> "RUNNING"
    }

    private fun mapToolType(kind: String, title: String): ToolType = when (kind.lowercase()) {
        "read" -> ToolType.VIEW_FILE
        "edit", "delete", "move" -> ToolType.EDIT_FILE
        "execute" -> ToolType.BASH
        "search" -> if (title.contains("glob", ignoreCase = true) || title.contains("find", ignoreCase = true)) ToolType.FIND else ToolType.GREP_SEARCH
        "fetch" -> ToolType.READ_URL
        else -> ToolType.UNKNOWN
    }

    private fun formatPayload(el: JsonElement): String = when (el) {
        is JsonPrimitive -> el.contentOrNull ?: el.toString()
        is JsonObject -> el.str("command") ?: el.str("path") ?: el.str("file_path") ?: el.toString()
        is JsonArray -> el.arr()?.joinToString("\n") { formatPayload(it) }.orEmpty()
    }

    private fun extractFilePath(el: JsonElement?): String? {
        val obj = el?.obj() ?: return null
        return obj.str("path") ?: obj.str("file_path") ?: obj.str("target_file")
    }
}
