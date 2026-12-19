package com.antigravity.samsung

import com.antigravity.samsung.runtime.AppPreferences
import com.antigravity.samsung.runtime.ApprovalGate
import com.antigravity.samsung.runtime.ExecutionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApprovalGateTest {

    @Before
    fun setUp() {
        ApprovalGate.cancelAll()
    }

    @After
    fun tearDown() {
        ApprovalGate.cancelAll()
    }

    @Test
    fun turboModeReturnsTrueImmediatelyWithoutExposingPendingApproval() = runBlocking {
        assertNull(ApprovalGate.pendingApproval.value)

        val approved = ApprovalGate.requestApprovalIfNeeded(
            mode = ExecutionMode.TURBO,
            toolName = "shizuku_shell",
            summary = "Run shell command",
            detail = "id"
        )

        assertTrue(approved)
        assertNull(ApprovalGate.pendingApproval.value)
    }

    @Test
    fun requestReviewExposesPendingApprovalAndResolvesOnRespond() = runBlocking {
        // 1. Allow path
        val allowJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.REQUEST_REVIEW,
                toolName = "shizuku_shell",
                summary = "Run ADB shell",
                detail = "dumpsys battery",
                timeoutMs = 5_000L
            )
        }

        val allowPending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("shizuku_shell", allowPending.toolName)
        assertEquals("Run ADB shell", allowPending.summary)
        assertEquals("dumpsys battery", allowPending.detail)

        ApprovalGate.respond(allowPending.id, true)
        assertTrue(allowJob.await())
        assertNull(ApprovalGate.pendingApproval.value)

        // 2. Deny path
        val denyJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.REQUEST_REVIEW,
                toolName = "manage_apps",
                summary = "Force stop app",
                detail = "com.example.app",
                timeoutMs = 5_000L
            )
        }

        val denyPending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("manage_apps", denyPending.toolName)

        ApprovalGate.respond(denyPending.id, false)
        assertFalse(denyJob.await())
        assertNull(ApprovalGate.pendingApproval.value)
    }

    @Test
    fun cancelAllResolvesPendingWaiterToFalseAndClearsPendingApproval() = runBlocking {
        val job = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.REQUEST_REVIEW,
                toolName = "local_shell",
                summary = "Run local command",
                detail = "ls -la",
                timeoutMs = 5_000L
            )
        }

        val pending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("local_shell", pending.toolName)

        ApprovalGate.cancelAll()

        assertFalse(job.await())
        assertNull(ApprovalGate.pendingApproval.value)
    }

    @Test
    fun queuedRequestExpiresWhileWaitingBehindActivePrompt() = runBlocking {
        val firstJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.REQUEST_REVIEW,
                toolName = "first_tool",
                summary = "Hold gate",
                detail = "sleep 1",
                timeoutMs = 5_000L
            )
        }

        val firstPending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("first_tool", firstPending.toolName)

        // Second request arrives while first holds the Mutex and has a short arrival deadline.
        val queuedJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.REQUEST_REVIEW,
                toolName = "queued_tool",
                summary = "Should expire while queued",
                detail = "echo stale",
                timeoutMs = 150L
            )
        }

        val queuedResult = withTimeout(2_000L) { queuedJob.await() }
        assertFalse(queuedResult)
        assertEquals(firstPending.id, ApprovalGate.pendingApproval.value?.id)

        // Approving the first request clears pendingApproval without surfacing the expired queued prompt.
        ApprovalGate.respond(firstPending.id, true)
        assertTrue(firstJob.await())
        assertNull(ApprovalGate.pendingApproval.value)
    }

    @Test
    fun forceReviewRequiresApprovalEvenInTurboMode() = runBlocking {
        // Allow path with forceReview = true under TURBO
        val allowJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.TURBO,
                toolName = "self_upgrade_install",
                summary = "Install APK upgrade",
                detail = "v1.2.0",
                timeoutMs = 5_000L,
                forceReview = true
            )
        }

        val allowPending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("self_upgrade_install", allowPending.toolName)
        ApprovalGate.respond(allowPending.id, true)
        assertTrue(allowJob.await())
        assertNull(ApprovalGate.pendingApproval.value)

        // Deny path with forceReview = true under TURBO
        val denyJob = async(Dispatchers.Default) {
            ApprovalGate.requestApprovalIfNeeded(
                mode = ExecutionMode.TURBO,
                toolName = "self_improve_dispatch",
                summary = "Dispatch CI workflow",
                detail = "ref=main",
                timeoutMs = 5_000L,
                forceReview = true
            )
        }

        val denyPending = withTimeout(5_000L) {
            ApprovalGate.pendingApproval.filterNotNull().first()
        }
        assertEquals("self_improve_dispatch", denyPending.toolName)
        ApprovalGate.respond(denyPending.id, false)
        assertFalse(denyJob.await())
        assertNull(ApprovalGate.pendingApproval.value)
    }

    @Test
    fun appPreferencesIsValidBaseUrlEnforcesHttps() {
        assertFalse(AppPreferences.isValidBaseUrl("http://evil.example"))
        assertFalse(AppPreferences.isValidBaseUrl("http://127.0.0.1:8080"))
        assertFalse(AppPreferences.isValidBaseUrl("https://"))
        assertFalse(AppPreferences.isValidBaseUrl("ftp://api.example.com"))

        assertTrue(AppPreferences.isValidBaseUrl(""))
        assertTrue(AppPreferences.isValidBaseUrl("   "))
        assertTrue(AppPreferences.isValidBaseUrl("https://api.example.com"))
        assertTrue(AppPreferences.isValidBaseUrl("https://api.example.com/v1"))
    }

    @Test
    fun appPreferencesIsValidGithubRepoValidation() {
        assertTrue(AppPreferences.isValidGithubRepo("jimone1/antigravity-samsung"))
        assertTrue(AppPreferences.isValidGithubRepo("my-org_1/repo.name-2"))

        assertFalse(AppPreferences.isValidGithubRepo("../evil"))
        assertFalse(AppPreferences.isValidGithubRepo("a/b/c"))
        assertFalse(AppPreferences.isValidGithubRepo(""))
        assertFalse(AppPreferences.isValidGithubRepo("   "))
        assertFalse(AppPreferences.isValidGithubRepo("http://github.com/a/b"))
        assertFalse(AppPreferences.isValidGithubRepo("owner/.."))
        assertFalse(AppPreferences.isValidGithubRepo("./repo"))
    }
}
