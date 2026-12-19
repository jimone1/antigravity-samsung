package com.antigravity.samsung

import com.antigravity.samsung.runtime.HealthMonitor
import com.antigravity.samsung.runtime.HealthSeverity
import com.antigravity.samsung.runtime.LogRedactor
import com.antigravity.samsung.runtime.TelemetryReporter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelemetryAndHealthTest {

    @Before
    fun setUp() {
        HealthMonitor.onHighSeverityEvent = null
        HealthMonitor.clearAll()
    }

    @After
    fun tearDown() {
        HealthMonitor.onHighSeverityEvent = null
        HealthMonitor.clearAll()
    }

    @Test
    fun logRedactorScrubsSecretsUrlsEmailsAndShellArgsWhilePreservingExitCode() {
        val geminiKey = "AIzaSyA1234567890abcdefghijklmnop"
        val classicPat = "ghp_1234567890abcdefABCDEF123456"
        val finePat = "github_pat_11ABCDEFG_0123456789abcdefghij"
        val oauthToken = "ya29.a0AfB_byC1234567890abcdefghijklmnop"
        val bearer = "Bearer superSecretBearerToken99"
        val oauthUrl = "https://accounts.google.com/auth?code=123&state=xyz"
        val email = "user@gmail.com"

        val sample = """
            key=$geminiKey pat=$classicPat fine=$finePat
            oauth=$oauthToken auth=$bearer
            url=$oauthUrl mail=$email token=abc exit_code=0
            shizuku_shell: dumpsys notification --secret
        """.trimIndent()

        val redacted = LogRedactor.redact(sample)

        assertFalse(redacted.contains(geminiKey))
        assertFalse(redacted.contains(classicPat))
        assertFalse(redacted.contains(finePat))
        assertFalse(redacted.contains(oauthToken))
        assertFalse(redacted.contains("superSecretBearerToken99"))
        assertFalse(redacted.contains("code=123"))
        assertFalse(redacted.contains("state=xyz"))
        assertFalse(redacted.contains(email))
        assertFalse(redacted.contains("token=abc"))
        assertFalse(redacted.contains("--secret"))
        assertFalse(redacted.contains("notification"))

        assertTrue(redacted.contains("<gemini-key>"))
        assertTrue(redacted.contains("<github-pat>"))
        assertTrue(redacted.contains("<oauth-token>"))
        assertTrue(redacted.contains("Bearer <redacted>"))
        assertTrue(redacted.contains("https://accounts.google.com/auth?<redacted>"))
        assertTrue(redacted.contains("<email>"))
        assertTrue(redacted.contains("token=<redacted>"))
        assertTrue(redacted.contains("exit_code=0"))
        assertTrue(redacted.contains("shizuku_shell: dumpsys <args-redacted>"))

        // Hardened patterns: JSON-quoted secrets, hyphenated headers, Cookie, Basic, JWT, refresh token, sk-, fragment, custom_* tools
        val hardenedSample = """
            {"access_token":"abc123456","api_key":"xyz987654"}
            x-goog-api-key: secretval
            Cookie: sid=12345
            Authorization: Basic dXNlcjpwYXNz
            jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.sig12345
            refresh=1//0gAbCdEfGhIjKlMnOpQrStUvWxYz12345
            proxy=sk-live1234567890abcdef
            redirect=https://accounts.google.com/callback#access_token=abc
            [12:34:55] custom_battery (shizuku): dumpsys battery --secret
            second_line_secret_arg
            [12:34:56] exit_code=0
        """.trimIndent()

        val hardenedRedacted = LogRedactor.redact(hardenedSample)
        assertFalse(hardenedRedacted.contains("abc123456"))
        assertFalse(hardenedRedacted.contains("xyz987654"))
        assertFalse(hardenedRedacted.contains("secretval"))
        assertFalse(hardenedRedacted.contains("sid=12345"))
        assertFalse(hardenedRedacted.contains("dXNlcjpwYXNz"))
        assertFalse(hardenedRedacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(hardenedRedacted.contains("sig12345"))
        assertFalse(hardenedRedacted.contains("1//0gAbCdEfGhIjKlMnOpQrStUvWxYz12345"))
        assertFalse(hardenedRedacted.contains("sk-live1234567890abcdef"))
        assertFalse(hardenedRedacted.contains("#access_token=abc"))
        assertFalse(hardenedRedacted.contains("--secret"))
        assertFalse(hardenedRedacted.contains("battery --secret"))
        assertFalse(hardenedRedacted.contains("second_line_secret_arg"))
        assertTrue(hardenedRedacted.contains("custom_battery: dumpsys <args-redacted>"))
        assertTrue(hardenedRedacted.contains("exit_code=0"))
    }

    @Test
    fun logRedactorStripsBenignAndroidTimezoneInitNoise() {
        val raw = """
            ERROR: logging before google.Init: initialized Android local timezone to America/New_York
            1.6.1
        """.trimIndent()

        assertTrue(
            LogRedactor.isBenignAndroidInitLine(
                "ERROR: logging before google.Init: initialized Android local timezone to America/New_York"
            )
        )
        assertFalse(LogRedactor.isBenignAndroidInitLine("1.6.1"))
        assertEquals("1.6.1", LogRedactor.stripBenignNoise(raw).trim())
    }

    @Test
    fun healthMonitorDeduplicatesRaisesBannerDismissesAndRedactsSnapshot() {
        val baseTime = 1_766_150_000_000L
        var callbackCount = 0
        HealthMonitor.onHighSeverityEvent = { callbackCount++ }

        // WARN does not raise activeBanner or high-severity callback
        val warnEv = HealthMonitor.report(
            code = "CONVERSATION_SYNC_FAIL",
            severity = HealthSeverity.WARN,
            title = "Sync delayed",
            detail = "Minor glitch",
            nowMs = baseTime
        )
        assertNotNull(warnEv)
        assertNull(HealthMonitor.activeBanner.value)
        assertEquals(0, callbackCount)

        // ERROR raises activeBanner and invokes callback once
        val errEv = HealthMonitor.report(
            code = "AGY_SEND_FAIL",
            severity = HealthSeverity.ERROR,
            title = "Send failed for user@gmail.com",
            detail = "token=secret123 exit_code=1",
            nowMs = baseTime + 1_000L
        )
        assertNotNull(errEv)
        assertEquals(1, callbackCount)
        assertEquals(errEv!!.id, HealthMonitor.activeBanner.value?.id)
        assertFalse(errEv.title.contains("user@gmail.com"))
        assertFalse(errEv.detail.contains("secret123"))

        // Duplicate mid-window (at +4 min) is suppressed without resetting the fixed 5-min lastNotifiedMs window
        val dupEv = HealthMonitor.report(
            code = "AGY_SEND_FAIL",
            severity = HealthSeverity.ERROR,
            title = "Send failed again",
            detail = "retry failed",
            nowMs = baseTime + 4 * 60_000L
        )
        assertNull(dupEv)
        assertEquals(1, callbackCount)
        assertEquals(2, HealthMonitor.events.value.first { it.code == "AGY_SEND_FAIL" }.occurrences)
        assertEquals(2, HealthMonitor.activeBanner.value?.occurrences)

        // Dismiss with wrong ID keeps banner; dismiss with matching ID clears it
        HealthMonitor.dismissBanner("non-matching-id")
        assertNotNull(HealthMonitor.activeBanner.value)
        HealthMonitor.dismissBanner(errEv.id)
        assertNull(HealthMonitor.activeBanner.value)

        // Same fingerprint past 5 minutes from lastNotifiedMs (only 1m2s after suppressed duplicate) MUST re-emit!
        val reEmittedEv = HealthMonitor.report(
            code = "AGY_SEND_FAIL",
            severity = HealthSeverity.ERROR,
            title = "Send failed past fixed window",
            detail = "exit_code=2",
            nowMs = baseTime + 5 * 60_000L + 2_000L
        )
        assertNotNull(reEmittedEv)
        assertEquals(2, callbackCount)
        assertEquals(reEmittedEv!!.id, HealthMonitor.activeBanner.value?.id)

        // CRITICAL raises new banner
        val critEv = HealthMonitor.report(
            code = "AGY_BINARY_FAIL",
            severity = HealthSeverity.CRITICAL,
            title = "Binary crashed",
            detail = "exit_code=139",
            nowMs = baseTime + 6 * 60_000L
        )
        assertNotNull(critEv)
        assertEquals(3, callbackCount)
        assertEquals(critEv!!.id, HealthMonitor.activeBanner.value?.id)

        // Snapshot redacts secrets and strips benign Android init noise
        val snapshot = HealthMonitor.buildRedactedSnapshot(
            appVersion = "1.4.0 (5)",
            agyVersion = "1.6.1",
            deviceSummary = "Samsung SM-S928U",
            shizukuStatus = "Ready",
            mcpPort = 41234,
            recentLogs = listOf(
                "ERROR: logging before google.Init: initialized Android local timezone to America/New_York",
                "Auth header Bearer myTopSecretToken12345 for user@gmail.com",
                "CLI key AIzaSyB9876543210zyxwvutsrqponmlk exit_code=0"
            )
        )
        assertFalse(snapshot.contains("initialized Android local timezone"))
        assertFalse(snapshot.contains("myTopSecretToken12345"))
        assertFalse(snapshot.contains("user@gmail.com"))
        assertFalse(snapshot.contains("AIzaSyB9876543210zyxwvutsrqponmlk"))
        assertTrue(snapshot.contains("Bearer <redacted>"))
        assertTrue(snapshot.contains("<gemini-key>"))
        assertTrue(snapshot.contains("exit_code=0"))
    }

    @Test
    fun telemetryReporterIsSafePrivateRepoResponseFailsClosed() {
        assertTrue(TelemetryReporter.isSafePrivateRepoResponse(200, """{"id":1,"private":true}"""))

        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(200, """{"id":1,"private":false}"""))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(200, """{"id":1,"name":"repo"}"""))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(200, """{"id":1,"private":null}"""))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(200, """{"id":1,"private":"true"}"""))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(200, "not-valid-json"))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(404, """{"private":true}"""))
        assertFalse(TelemetryReporter.isSafePrivateRepoResponse(301, """{"private":true}"""))
    }
}
