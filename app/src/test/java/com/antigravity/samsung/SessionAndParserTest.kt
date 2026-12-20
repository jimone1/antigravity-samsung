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
        assertEquals("会话 conv-nul", second.title)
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
    fun parsesRealAgyConversationsListTableAndIgnoresPreCompactBackups() {
        val realCliTable = """
            Saved conversations: 2 (total 512.0 KB)

            ID                                    SIZE      MODIFIED          STATUS  TITLE
            c8bb7e82-f9f2-4013-9c8c-874f9d86ce49  480.0 KB  2026-12-20 00:34  idle    Hello Samsung
            11223344-5566-7788-99aa-bbccddeeff00  32.0 KB   2026-12-20 00:40  active  (untitled)

            Pre-compact backups:
            ID                                    SIZE      MODIFIED          TITLE
            deadbeef-0000-4000-8000-000000000001  120.0 KB  2026-12-19 23:00  Old Backup Row
        """.trimIndent()

        val parsed = ConversationListParser.parse(realCliTable)
        assertEquals(2, parsed.size)

        assertEquals("c8bb7e82-f9f2-4013-9c8c-874f9d86ce49", parsed[0].id)
        assertEquals("Hello Samsung", parsed[0].title)
        assertTrue("Expected parsed local timestamp > 0", parsed[0].updatedAtMs > 0L)
        assertFalse(parsed[0].isRemote)

        assertEquals("11223344-5566-7788-99aa-bbccddeeff00", parsed[1].id)
        assertEquals("会话 11223344", parsed[1].title)
        assertTrue(parsed[1].updatedAtMs > 0L)
        assertFalse(parsed[1].isRemote)

        assertFalse(parsed.any { it.id == "deadbeef-0000-4000-8000-000000000001" })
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
        assertFalse("Plain-text rows must not infer isRemote from title text", parsed[0].isRemote)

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
    fun modelListParserParsesRealTabSeparatedAgyModelsAndJson() {
        val esc = "\u001B"
        val realTabbedOutput = """
            ERROR: logging before google.Init: initialized Android local timezone to America/New_York
            $esc[32mgemini-4-neon-high	Gemini 4 Neon (High)$esc[0m
            gemini-4-neon-xhigh	Gemini 4 Neon (XHigh)
            gemini-4-neon-medium	Gemini 4 Neon (Medium)
            gemini-4-neon-low	Gemini 4 Neon (Low)
            gemini-4-carbon-high	Gemini 4 Carbon (High)
            gemini-4-carbon-medium	Gemini 4 Carbon (Medium)
            gemini-4-carbon-low	Gemini 4 Carbon (Low)
            gemini-3.1-pro-high	Gemini 3.1 Pro (High)
            gemini-3.1-pro-low	Gemini 3.1 Pro (Low)
        """.trimIndent()

        val parsed = ModelListParser.parseCliModels(realTabbedOutput)
        assertEquals(ModelOption("", "自动默认", listOf("low", "high")), parsed.first())
        assertEquals(4, parsed.size) // default + 3 families

        val badEffortIds = setOf("high", "medium", "low", "xhigh", "max", "none")
        assertFalse(
            "Must never produce raw effort names as model IDs: $parsed",
            parsed.any { it.id.lowercase() in badEffortIds }
        )

        val neon = parsed.first { it.id == "gemini-4-neon" }
        assertEquals("Gemini 4 Neon", neon.label)
        assertEquals(listOf("low", "medium", "high", "xhigh"), neon.supportedEfforts)

        val carbon = parsed.first { it.id == "gemini-4-carbon" }
        assertEquals(listOf("low", "medium", "high"), carbon.supportedEfforts)

        val pro = parsed.first { it.id == "gemini-3.1-pro" }
        assertEquals("Gemini 3.1 Pro", pro.label)
        assertEquals(listOf("low", "high"), pro.supportedEfforts)

        // Per-model effort helpers
        assertTrue(ModelListParser.hasEmbeddedEffortSuffix("gemini-4-neon-low"))
        assertTrue(ModelListParser.hasEmbeddedEffortSuffix("claude-opus-5-5-max"))
        assertFalse(ModelListParser.hasEmbeddedEffortSuffix("gemini-4-neon"))
        assertFalse(ModelListParser.hasEmbeddedEffortSuffix(""))

        assertEquals(
            listOf("", "low", "high"),
            ModelListParser.allowedEffortsForModel("gemini-3.1-pro", parsed).map { it.id }
        )
        assertEquals(
            listOf(""),
            ModelListParser.allowedEffortsForModel("gemini-4-neon-low", parsed).map { it.id }
        )

        assertEquals("", ModelListParser.coerceEffortForModel("gemini-3.1-pro", "medium", parsed))
        assertEquals("high", ModelListParser.coerceEffortForModel("gemini-3.1-pro", "high", parsed))
        assertEquals("xhigh", ModelListParser.coerceEffortForModel("gemini-4-neon", "xhigh", parsed))
        assertEquals("", ModelListParser.coerceEffortForModel("gemini-4-carbon", "xhigh", parsed))
        assertEquals("", ModelListParser.coerceEffortForModel("gemini-4-neon-low", "high", parsed))

        // JSON format support
        val jsonOutput = """
            {"models":[
              {"id":"gemini-4-neon-high","label":"Gemini 4 Neon (High)"},
              {"id":"gemini-4-neon-low","label":"Gemini 4 Neon (Low)"},
              {"id":"gemini-5-preview","display_name":"Gemini 5 Preview"},
              {"id":"--evil-flag","label":"Should Drop"}
            ]}
        """.trimIndent()
        val fromJson = ModelListParser.parseCliModels(jsonOutput)
        assertEquals(ModelOption("", "自动默认", listOf("low", "high")), fromJson.first())
        assertTrue(fromJson.any { it.id == "gemini-5-preview" && it.label == "Gemini 5 Preview" })
        assertEquals(listOf("low", "high"), fromJson.first { it.id == "gemini-4-neon" }.supportedEfforts)
        assertFalse(fromJson.any { it.id == "--evil-flag" })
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
        assertEquals("Gemini 4 Neon", ModelListParser.displayLabelForModel("gemini-4-neon"))
        assertEquals("custom-model", ModelListParser.displayLabelForModel("custom-model"))

        assertEquals("默认", ModelListParser.displayLabelForEffort(""))
        assertEquals("无", ModelListParser.displayLabelForEffort("none"))
        assertEquals("Low", ModelListParser.displayLabelForEffort("low"))
        assertEquals("Medium", ModelListParser.displayLabelForEffort("medium"))
        assertEquals("High", ModelListParser.displayLabelForEffort("high"))
        assertEquals("Extra", ModelListParser.displayLabelForEffort("xhigh"))
        assertEquals("Max", ModelListParser.displayLabelForEffort("max"))
    }
}
