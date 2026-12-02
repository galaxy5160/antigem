package ai.antigem.data.agent.cline

import ai.antigem.data.agent.opencode.obj
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClineTranscriptTest {

    @Test
    fun foldsStreamingChunksAndToolCalls() {
        val t = ClineTranscript("sess-1")
        t.modelId = "gemini-2.5-flash"
        t.startLocalUserTurn("Check README")

        val thought = ClineJson.parseToJsonElement(
            """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Looking at README"}}"""
        ).obj()!!
        val toolStart = ClineJson.parseToJsonElement(
            """{"sessionUpdate":"tool_call","toolCallId":"tc1","title":"read_files: README.md","kind":"read","status":"pending","rawInput":{"path":"README.md"}}"""
        ).obj()!!
        val toolDone = ClineJson.parseToJsonElement(
            """{"sessionUpdate":"tool_call_update","toolCallId":"tc1","status":"completed","rawOutput":"Hello World"}"""
        ).obj()!!
        val msg = ClineJson.parseToJsonElement(
            """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done checking!"}}"""
        ).obj()!!

        t.applySessionUpdate(thought)
        t.applySessionUpdate(toolStart)
        t.applySessionUpdate(toolDone)
        t.applySessionUpdate(msg)
        t.finishTurn()

        val msgs = t.toMessages()
        assertEquals(2, msgs.size)
        assertEquals(MessageRole.USER, msgs[0].role)
        assertEquals("Check README", msgs[0].content)

        val assistant = msgs[1]
        assertEquals(MessageRole.ASSISTANT, assistant.role)
        assertFalse(assistant.isStreaming)
        assertEquals("Looking at README", assistant.thoughtText)
        assertEquals("Done checking!", assistant.content)
        assertEquals(1, assistant.toolCalls.size)
        assertEquals(ToolType.VIEW_FILE, assistant.toolCalls[0].toolType)
        assertEquals("SUCCESS", assistant.toolCalls[0].status)
        assertEquals("README.md", assistant.toolCalls[0].filePath)
        assertTrue(assistant.toolCalls[0].output.contains("Hello World"))
    }
}
