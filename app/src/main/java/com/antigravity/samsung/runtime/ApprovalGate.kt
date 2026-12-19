package com.antigravity.samsung.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class ExecutionMode {
    REQUEST_REVIEW,
    TURBO
}

data class PendingToolApproval(
    val id: String,
    val toolName: String,
    val summary: String,
    val detail: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

/**
 * Serialized human-in-the-loop approval gate for privileged or side-effecting MCP tool calls.
 */
object ApprovalGate {
    private val mutex = Mutex()
    private val stateLock = Any()
    private val cancelEpoch = AtomicLong(0L)

    private val _pendingApproval = MutableStateFlow<PendingToolApproval?>(null)
    val pendingApproval: StateFlow<PendingToolApproval?> = _pendingApproval.asStateFlow()

    private var activeId: String? = null
    private var activeDeferred: CompletableDeferred<Boolean>? = null

    suspend fun requestApprovalIfNeeded(
        mode: ExecutionMode,
        toolName: String,
        summary: String,
        detail: String,
        timeoutMs: Long = 60_000L,
        forceReview: Boolean = false
    ): Boolean {
        if (!forceReview && mode == ExecutionMode.TURBO) return true
        if (timeoutMs <= 0L) return false

        val myEpoch = cancelEpoch.get()
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)

        return withTimeoutOrNull(timeoutMs) {
            mutex.withLock {
                if (cancelEpoch.get() != myEpoch) return@withLock false
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) return@withLock false

                val id = UUID.randomUUID().toString()
                val deferred = CompletableDeferred<Boolean>()
                val request = PendingToolApproval(
                    id = id,
                    toolName = toolName,
                    summary = summary,
                    detail = detail
                )

                synchronized(stateLock) {
                    if (cancelEpoch.get() != myEpoch) return@withLock false
                    activeId = id
                    activeDeferred = deferred
                    _pendingApproval.value = request
                }

                try {
                    withTimeoutOrNull(remainingMs) { deferred.await() } ?: false
                } finally {
                    synchronized(stateLock) {
                        if (activeId == id) {
                            activeId = null
                            activeDeferred = null
                            _pendingApproval.value = null
                        }
                    }
                }
            }
        } ?: false
    }

    fun respond(approvalId: String, approved: Boolean) {
        val deferred = synchronized(stateLock) {
            if (activeId == approvalId) {
                val d = activeDeferred
                activeId = null
                activeDeferred = null
                _pendingApproval.value = null
                d
            } else {
                null
            }
        }
        deferred?.complete(approved)
    }

    fun cancelAll() {
        cancelEpoch.incrementAndGet()
        val deferred = synchronized(stateLock) {
            val d = activeDeferred
            activeId = null
            activeDeferred = null
            _pendingApproval.value = null
            d
        }
        deferred?.complete(false)
    }
}
