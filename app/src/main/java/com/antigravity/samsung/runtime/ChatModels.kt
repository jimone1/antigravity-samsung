package com.antigravity.samsung.runtime

import java.util.UUID

sealed class ChatItem {
    abstract val id: String

    data class UserMessage(
        override val id: String = UUID.randomUUID().toString(),
        val text: String
    ) : ChatItem()

    data class AssistantMessage(
        override val id: String = UUID.randomUUID().toString(),
        val text: String,
        val isStreaming: Boolean = true,
        val metaFooter: String? = null,
        val isError: Boolean = false
    ) : ChatItem()

    data class ToolCard(
        override val id: String,
        val stepIndex: Int,
        val toolName: String,
        val state: String,
        val parametersJson: String,
        val output: String,
        val errorMessage: String?,
        val durationSeconds: Double?
    ) : ChatItem()

    data class SystemNotice(
        override val id: String = UUID.randomUUID().toString(),
        val text: String
    ) : ChatItem()
}

sealed class SessionState {
    data object Idle : SessionState()
    data object Ready : SessionState()
    data object Thinking : SessionState()
    data class Error(val message: String) : SessionState()

    fun label(): String = when (this) {
        is Idle -> "待机"
        is Ready -> "agy 就绪"
        is Thinking -> "思考 / 执行中…"
        is Error -> "异常"
    }
}

sealed class AuthStatus {
    data object Checking : AuthStatus()
    data class SignedIn(val detail: String) : AuthStatus()
    data class SignedOut(val detail: String) : AuthStatus()
}

sealed class OAuthLoginState {
    data object Idle : OAuthLoginState()
    data object Launching : OAuthLoginState()
    data class WaitingForCode(val authUrl: String) : OAuthLoginState()
    data object Verifying : OAuthLoginState()
    data class Success(val message: String) : OAuthLoginState()
    data class Failed(val message: String) : OAuthLoginState()
}
