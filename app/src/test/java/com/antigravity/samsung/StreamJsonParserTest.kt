package com.antigravity.samsung

import com.antigravity.samsung.runtime.StreamEvent
import com.antigravity.samsung.runtime.StreamJsonParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamJsonParserTest {

    @Test
    fun encodesUserTurnAsExpectedNdjson() {
        val line = StreamJsonParser.buildUserTurnJson("Check Samsung battery")
        val obj = JSONObject(line)
        assertEquals("user", obj.getString("event"))
        assertEquals("Check Samsung battery", obj.getJSONObject("message").getString("content"))
    }

    @Test
    fun parsesInitToolAndResultEvents() {
        val initLine =
            """{"event":"init","conversation_id":"conv-123","init":{"cwd":"/sdcard/AntigravityWorkspace","tools":["run_command","mcp_samsung_shizuku_shell"],"permission_mode":"always-proceed"}}"""
        val init = StreamJsonParser.parseLine(initLine) as StreamEvent.Init
        assertEquals("conv-123", init.conversationId)
        assertEquals(2, init.tools.size)
        assertEquals("always-proceed", init.permissionMode)

        val deltaLine =
            """{"event":"step_update","step_update":{"conversation_id":"conv-123","step_index":2,"state":"ACTIVE","step_type":"agent_response","text_delta":"Hello Samsung!"}}"""
        val delta = StreamJsonParser.parseLine(deltaLine) as StreamEvent.AgentTextDelta
        assertEquals("Hello Samsung!", delta.textDelta)
        assertEquals(2, delta.stepIndex)

        val toolLine =
            """{"event":"step_update","step_update":{"conversation_id":"conv-123","step_index":3,"state":"DONE","step_type":"tool","tool_name":"shizuku_shell","duration_seconds":0.14,"tool_info":{"name":"shizuku_shell","parameters":{"command":"id"},"output":"uid=2000(shell)"}}}"""
        val tool = StreamJsonParser.parseLine(toolLine) as StreamEvent.ToolStep
        assertEquals("shizuku_shell", tool.toolName)
        assertEquals("DONE", tool.state)
        assertTrue(tool.output.contains("uid=2000"))
        assertNull(tool.errorMessage)

        val resultLine =
            """{"event":"result","result":{"conversation_id":"conv-123","status":"SUCCESS","response":"Done.","duration_seconds":2.5,"usage":{"input_tokens":500,"output_tokens":120,"thinking_tokens":80,"total_tokens":700}}}"""
        val res = StreamJsonParser.parseLine(resultLine) as StreamEvent.Result
        assertEquals("SUCCESS", res.status)
        assertEquals(700, res.totalTokens)
        assertEquals(2.5, res.durationSeconds ?: 0.0, 0.001)
    }

    @Test
    fun parsesExplicitJsonNullsAndMissingStatus() {
        val resultLine =
            """{"event":"result","result":{"conversation_id":null,"response":"All good","error":null,"duration_seconds":null,"usage":{"total_tokens":42}}}"""
        val res = StreamJsonParser.parseLine(resultLine) as StreamEvent.Result
        assertNull(res.error)
        assertEquals("SUCCESS", res.status)
        assertEquals("", res.conversationId)
        assertNull(res.durationSeconds)
        assertEquals("All good", res.response)
        assertEquals(42, res.totalTokens)

        val toolNullLine =
            """{"event":"step_update","step_update":{"step_index":4,"state":"DONE","step_type":"tool","tool_name":"shizuku_shell","duration_seconds":null,"tool_info":{"name":"shizuku_shell","parameters":null,"output":null,"error":null}}}"""
        val tool = StreamJsonParser.parseLine(toolNullLine) as StreamEvent.ToolStep
        assertEquals("shizuku_shell", tool.toolName)
        assertEquals("", tool.parametersJson)
        assertEquals("", tool.output)
        assertNull(tool.errorMessage)
        assertNull(tool.durationSeconds)

        val initNullLine =
            """{"event":"init","conversation_id":null,"init":{"tools":[null,"shizuku_shell"],"permission_mode":null}}"""
        val init = StreamJsonParser.parseLine(initNullLine) as StreamEvent.Init
        assertEquals("", init.conversationId)
        assertEquals(listOf("shizuku_shell"), init.tools)
        assertEquals("", init.permissionMode)
    }

    @Test
    fun extractsOAuthUrlFromNoBrowserOutput() {
        val sample = "Open this URL in your browser:\nhttps://accounts.google.com/o/oauth2/v2/auth?client_id=abc&scope=openid\nPaste code:"
        val url = StreamJsonParser.extractFirstHttpsUrl(sample)
        assertNotNull(url)
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&scope=openid", url)
    }

    @Test
    fun extractFirstHttpsUrlStripsTrailingPunctuation() {
        val inParensAndComma =
            "Please sign in at (https://accounts.google.com/o/oauth2/v2/auth?client_id=xyz&scope=openid), then return."
        assertEquals(
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=xyz&scope=openid",
            StreamJsonParser.extractFirstHttpsUrl(inParensAndComma)
        )

        val withTrailingPeriod = "Visit https://example.com/oauth/callback."
        assertEquals(
            "https://example.com/oauth/callback",
            StreamJsonParser.extractFirstHttpsUrl(withTrailingPeriod)
        )

        val mixedTrailing = "URL: https://example.com/auth?foo=bar).,"
        assertEquals(
            "https://example.com/auth?foo=bar",
            StreamJsonParser.extractFirstHttpsUrl(mixedTrailing)
        )
    }
}
