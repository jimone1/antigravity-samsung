package com.antigravity.samsung

import com.antigravity.samsung.runtime.ConversationListParser
import com.antigravity.samsung.runtime.ModelListParser
import com.antigravity.samsung.runtime.ModelOption
import com.antigravity.samsung.runtime.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SessionAndParserTest {

    @Test
    fun parsesJsonArrayAndObjectWithExplicitNullsTimestampsAndRemoteFlag() {
        val arrayJson = """
            [
              {
                "id": "conv-iso-001",
                "title": "Build Samsung APK",
                "project": "antigravity-samsung",
                "updated_at": "2026-12-19T14:30:00Z",
                "is_remote": true
              },
              {
                "conversation_id": "conv-null-002",
                "title": null,
                "name": null,
                "project": null,
                "updated_at": 1766154600,
                "is_remote": false
              },
              {
                "id": "../evil",
                "title": "Should be dropped"
              },
              {
                "id": "--help",
                "title": "Leading dash flag injection should be dropped"
              }
            ]
        """.trimIndent()

        val fromArray = ConversationListParser.parse(arrayJson)
        assertEquals(2, fromArray.size)

        val first = fromArray[0]
        assertEquals("conv-iso-001", first.id)
        assertEquals("Build Samsung APK", first.title)
        assertEquals("antigravity-samsung", first.project)
        assertEquals(Instant.parse("2026-12-19T14:30:00Z").toEpochMilli(), first.updatedAtMs)
        assertTrue(first.isRemote)

        val second = fromArray[1]
        assertEquals("conv-null-002", second.id)
        assertFalse("Explicit JSON null must not become literal \"null\"", second.title.equals("null", ignoreCase = true))
        assertEquals("conv-null-00", second.title)
        assertEquals("", second.project)
        assertEquals(1766154600_000L, second.updatedAtMs)
        assertFalse(second.isRemote)

        val wrappedObjectJson = """
            {
              "conversations": [
                {
                  "id": "conv-wrap-003",
                  "title": "Cloud Review",
                  "project_name": "Remote Hub",
                  "updatedAt": 1766154600123,
                  "is_remote": true
                },
                {
                  "id": "conv-wrap-003",
                  "title": "Duplicate should be skipped"
                }
              ]
            }
        """.trimIndent()

        val fromObject = ConversationListParser.parse(wrappedObjectJson)
        assertEquals(1, fromObject.size)
        assertEquals("conv-wrap-003", fromObject[0].id)
        assertEquals("Cloud Review", fromObject[0].title)
        assertEquals("Remote Hub", fromObject[0].project)
        assertEquals(1766154600123L, fromObject[0].updatedAtMs)
        assertTrue(fromObject[0].isRemote)

        // Unknown JSON object wrapper key falls back cleanly to plain-text UUID scanning
        val unknownWrapperJson = """
            {
              "unexpected_key": [
                {"uuid": "99887766-5544-3322-1100-aabbccddeeff", "label": "Recovered session"}
              ]
            }
        """.trimIndent()
        val fromUnknownWrapper = ConversationListParser.parse(unknownWrapperJson)
        assertEquals(1, fromUnknownWrapper.size)
        assertEquals("99887766-5544-3322-1100-aabbccddeeff", fromUnknownWrapper[0].id)
    }

    @Test
    fun parsesPlainTextUuidTableDeduplicatesAndDropsUnsafeLines() {
        val table = """
            ┌──────────────────────────────────────┬──────────────────────────────┐
            │ ID                                   │ Title                        │
            ├──────────────────────────────────────┼──────────────────────────────┤
            | 055a398f-db14-4c5f-abbb-1bf03f8120a7 | Fix Samsung build (remote)   |
            | 055a398f-db14-4c5f-abbb-1bf03f8120a7 | Duplicate UUID row           |
            | ../evil                              | Traversal attempt            |
            | 11223344-5566-7788-99aa-bbccddeeff00 | Local battery check 2026-12-19T15:00:00Z |
            └──────────────────────────────────────┴──────────────────────────────┘
        """.trimIndent()

        val parsed = ConversationListParser.parse(table)
        assertEquals(2, parsed.size)

        assertEquals("055a398f-db14-4c5f-abbb-1bf03f8120a7", parsed[0].id)
        assertEquals("Fix Samsung build (remote)", parsed[0].title)
        assertTrue(parsed[0].isRemote)

        assertEquals("11223344-5566-7788-99aa-bbccddeeff00", parsed[1].id)
        assertEquals("Local battery check", parsed[1].title)
        assertEquals(Instant.parse("2026-12-19T15:00:00Z").toEpochMilli(), parsed[1].updatedAtMs)
        assertFalse(parsed[1].isRemote)
    }

    @Test
    fun sessionStoreValidatesSessionIdsAndProjectNames() {
        // Valid session IDs
        assertTrue(SessionStore.isValidSessionId("055a398f-db14-4c5f-abbb-1bf03f8120a7"))
        assertTrue(SessionStore.isValidSessionId("conv_123.abc-9"))

        // Invalid session IDs
        assertFalse(SessionStore.isValidSessionId(""))
        assertFalse(SessionStore.isValidSessionId("   "))
        assertFalse(SessionStore.isValidSessionId("abc")) // too short (<4)
        assertFalse(SessionStore.isValidSessionId("--help"))
        assertFalse(SessionStore.isValidSessionId("-flag123"))
        assertFalse(SessionStore.isValidSessionId("../evil"))
        assertFalse(SessionStore.isValidSessionId("conv..1234"))
        assertFalse(SessionStore.isValidSessionId("conv/1234"))
        assertFalse(SessionStore.isValidSessionId("conv\n1234"))
        assertFalse(SessionStore.isValidSessionId("a".repeat(101)))

        // Valid project names
        assertTrue(SessionStore.isValidProjectName("antigravity-samsung"))
        assertTrue(SessionStore.isValidProjectName("Samsung App v1.3"))
        assertTrue(SessionStore.isValidProjectName("团队/移动项目"))
        assertTrue(SessionStore.isValidProjectName("a".repeat(64)))

        // Invalid project names
        assertFalse(SessionStore.isValidProjectName(""))
        assertFalse(SessionStore.isValidProjectName("   "))
        assertFalse(SessionStore.isValidProjectName("--model"))
        assertFalse(SessionStore.isValidProjectName("-x"))
        assertFalse(SessionStore.isValidProjectName("../secret"))
        assertFalse(SessionStore.isValidProjectName("proj..name"))
        assertFalse(SessionStore.isValidProjectName("/leading-slash"))
        assertFalse(SessionStore.isValidProjectName("trailing-slash/"))
        assertFalse(SessionStore.isValidProjectName("bad\u0000name"))
        assertFalse(SessionStore.isValidProjectName("bad\nname"))
        assertFalse(SessionStore.isValidProjectName("a".repeat(65)))
    }

    @Test
    fun modelListParserParsesJsonAndPlainTextWithAnsiAndNoiseStripping() {
        val jsonOutput = """
            ERROR: logging before google.Init: initialized Android local timezone to America/New_York
            {"models":[
              {"id":"gemini-4-neon","label":"Gemini Neon"},
              {"id":"gemini-4-neon","label":"Duplicate Neon"},
              {"id":"gemini-5-preview","display_name":"Gemini 5 Preview"},
              {"id":"--evil-flag","label":"Should Drop"}
            ]}
        """.trimIndent()

        val fromJson = ModelListParser.parseCliModels(jsonOutput)
        assertEquals(ModelOption("", "自动默认"), fromJson.first())
        assertTrue(fromJson.any { it.id == "gemini-5-preview" && it.label == "Gemini 5 Preview" })
        assertEquals(1, fromJson.count { it.id.equals("gemini-4-neon", ignoreCase = true) })
        assertFalse(fromJson.any { it.id == "--evil-flag" })
        // Merged with defaults
        assertTrue(fromJson.any { it.id == "claude-opus-5-5-medium" })

        val plainOutput = """
            ERROR: logging before google.Init: initialized Android local timezone to America/New_York
            Available models:
            ${""}[32m* gemini-4-neon        Gemini Neon${""}[0m
            * gemini-4-neon        Duplicate Neon
            * Custom Pro (gemini-4-pro-exp)
            * claude-opus-5-5-medium - Claude Opus 5.5
        """.trimIndent()

        val fromPlain = ModelListParser.parseCliModels(plainOutput)
        assertEquals(ModelOption("", "自动默认"), fromPlain.first())
        assertEquals(1, fromPlain.count { it.id.equals("gemini-4-neon", ignoreCase = true) })
        assertTrue(fromPlain.any { it.id == "gemini-4-pro-exp" && it.label == "Custom Pro" })
        assertTrue(fromPlain.any { it.id == "claude-sonnet-5-5-medium" })
    }

    @Test
    fun modelListParserValidatesIdsAndFormatsLabels() {
        assertTrue(ModelListParser.isValidModelId(""))
        assertTrue(ModelListParser.isValidModelId("gemini-4-neon"))
        assertTrue(ModelListParser.isValidModelId("Orchestrator (Neon)"))

        assertFalse(ModelListParser.isValidModelId("--dangerously-skip-permissions"))
        assertFalse(ModelListParser.isValidModelId("-x"))
        assertFalse(ModelListParser.isValidModelId("gemini\nneon"))
        assertFalse(ModelListParser.isValidModelId("a".repeat(81)))

        assertEquals("自动默认", ModelListParser.displayLabelForModel(""))
        assertEquals("Gemini Neon", ModelListParser.displayLabelForModel("gemini-4-neon"))
        assertEquals("custom-model", ModelListParser.displayLabelForModel("custom-model"))

        assertEquals("默认", ModelListParser.displayLabelForEffort(""))
        assertEquals("Low", ModelListParser.displayLabelForEffort("low"))
        assertEquals("Medium", ModelListParser.displayLabelForEffort("medium"))
        assertEquals("High", ModelListParser.displayLabelForEffort("high"))
        assertEquals("Extra", ModelListParser.displayLabelForEffort("xhigh"))
    }
}
