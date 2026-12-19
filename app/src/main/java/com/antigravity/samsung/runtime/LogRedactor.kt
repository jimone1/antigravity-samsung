package com.antigravity.samsung.runtime

/**
 * Pure JVM-testable redactor for internal diagnostic logs, health events, and telemetry snapshots.
 */
object LogRedactor {
    private val GEMINI_KEY_REGEX = Regex("AIza[0-9A-Za-z_-]{20,}")
    private val GITHUB_PAT_REGEX = Regex("(gh[pousr]_[0-9A-Za-z_]{16,}|github_pat_[0-9A-Za-z_]{20,})")
    private val OAUTH_TOKEN_REGEX = Regex("ya29\\.[0-9A-Za-z._-]{20,}")
    private val GOOGLE_REFRESH_TOKEN_REGEX = Regex("1//0[0-9A-Za-z_-]{20,}")
    private val SK_KEY_REGEX = Regex("\\bsk-[0-9A-Za-z_-]{16,}\\b")
    private val JWT_REGEX = Regex("\\beyJ[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b")
    private val BEARER_REGEX = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val BASIC_AUTH_REGEX = Regex("(?i)\\bBasic\\s+[A-Za-z0-9+/=]{6,}")
    private val COOKIE_REGEX = Regex("""(?i)(?:^|(?<=[\s,;]))((?:Set-)?Cookie)\s*:\s*[^\r\n]+""")
    private val URL_QUERY_OR_FRAGMENT_REGEX = Regex("""(https?://[^\s?#"'<>]+)([?#][^\s"'<>]+)""")
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val KV_SECRET_REGEX = Regex(
        """(?i)(?:^|(?<=[\s,;(\[{&]))(["']?)([A-Za-z0-9_-]*?(?:token|secret|password|api[-_]?key|authorization)|code)\1\s*[:=]\s*(?!Bearer\s+<redacted>|Basic\s+<redacted>)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;'"&}\]]+)"""
    )
    private val SHELL_ARGS_REGEX = Regex(
        """(shizuku_shell|local_shell|custom_[a-z0-9_]+)(?:\s*\([^)]*\))?:\s*([^\s\r\n]+)[^\r\n]*(?:\r?\n(?!\[\d{2}:\d{2}:\d{2}\]|```|##?\s|-\s).*)*"""
    )

    private val BENIGN_INIT_PATTERNS = listOf(
        Regex("(?i)ERROR:\\s*logging before\\b"),
        Regex("(?i)initialized Android local timezone to\\b")
    )

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        var out = input
        out = GEMINI_KEY_REGEX.replace(out, "<gemini-key>")
        out = GITHUB_PAT_REGEX.replace(out, "<github-pat>")
        out = OAUTH_TOKEN_REGEX.replace(out, "<oauth-token>")
        out = GOOGLE_REFRESH_TOKEN_REGEX.replace(out, "<oauth-refresh-token>")
        out = SK_KEY_REGEX.replace(out, "<api-key>")
        out = JWT_REGEX.replace(out, "<jwt>")
        out = BEARER_REGEX.replace(out, "Bearer <redacted>")
        out = BASIC_AUTH_REGEX.replace(out, "Basic <redacted>")
        out = COOKIE_REGEX.replace(out) { m -> "${m.groupValues[1]}: <redacted>" }
        out = URL_QUERY_OR_FRAGMENT_REGEX.replace(out) { m ->
            val sep = if (m.groupValues[2].startsWith("#")) "#" else "?"
            "${m.groupValues[1]}$sep<redacted>"
        }
        out = EMAIL_REGEX.replace(out, "<email>")
        out = KV_SECRET_REGEX.replace(out) { m ->
            val quote = m.groupValues[1]
            val key = m.groupValues[2]
            if (quote.isNotEmpty()) "$quote$key$quote: $quote<redacted>$quote" else "$key=<redacted>"
        }
        out = SHELL_ARGS_REGEX.replace(out) { m ->
            "${m.groupValues[1]}: ${m.groupValues[2]} <args-redacted>"
        }
        return out
    }

    fun isBenignAndroidInitLine(line: String): Boolean {
        if (line.isBlank()) return false
        return BENIGN_INIT_PATTERNS.any { it.containsMatchIn(line) }
    }

    fun stripBenignNoise(text: String): String {
        if (text.isEmpty()) return text
        return text.lineSequence()
            .filterNot { isBenignAndroidInitLine(it) }
            .joinToString("\n")
    }
}
