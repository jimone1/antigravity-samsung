package com.antigravity.samsung.runtime

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.net.URI
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

enum class AuthMode {
    OAUTH,
    GEMINI_API_KEY
}

class AppPreferences(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("antigravity_samsung_prefs", Context.MODE_PRIVATE)

    var authMode: AuthMode
        get() = runCatching {
            AuthMode.valueOf(prefs.getString(KEY_AUTH_MODE, AuthMode.OAUTH.name) ?: AuthMode.OAUTH.name)
        }.getOrDefault(AuthMode.OAUTH)
        set(value) {
            prefs.edit().putString(KEY_AUTH_MODE, value.name).apply()
        }

    var geminiApiKey: String by stringPref(KEY_GEMINI_API_KEY)
    var modelOverride: String by stringPref(KEY_MODEL)
    var reasoningEffort: String by stringPref(KEY_EFFORT)
    var githubPat: String by stringPref(KEY_GITHUB_PAT)

    var activeProject: String
        get() {
            val saved = prefs.getString(KEY_ACTIVE_PROJECT, "")?.trim().orEmpty()
            return if (saved.isEmpty() || SessionStore.isValidProjectName(saved)) saved else ""
        }
        set(value) {
            val trimmed = value.trim()
            val toStore = if (trimmed.isEmpty() || SessionStore.isValidProjectName(trimmed)) trimmed else ""
            prefs.edit().putString(KEY_ACTIVE_PROJECT, toStore).apply()
        }

    var isRemoteAgentMode: Boolean
        get() = prefs.getBoolean(KEY_REMOTE_AGENT_MODE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_REMOTE_AGENT_MODE, value).apply()
        }

    var githubRepo: String
        get() {
            val saved = prefs.getString(KEY_GITHUB_REPO, null)?.trim().orEmpty()
            return if (isValidGithubRepo(saved)) saved else DEFAULT_GITHUB_REPO
        }
        set(value) {
            val trimmed = value.trim()
            val toStore = when {
                trimmed.isEmpty() -> DEFAULT_GITHUB_REPO
                isValidGithubRepo(trimmed) -> trimmed
                else -> DEFAULT_GITHUB_REPO
            }
            prefs.edit().putString(KEY_GITHUB_REPO, toStore).apply()
        }

    var telemetryRepo: String
        get() {
            val saved = prefs.getString(KEY_TELEMETRY_REPO, null)?.trim().orEmpty()
            return if (isValidGithubRepo(saved)) saved else DEFAULT_TELEMETRY_REPO
        }
        set(value) {
            val trimmed = value.trim()
            val toStore = when {
                trimmed.isEmpty() -> DEFAULT_TELEMETRY_REPO
                isValidGithubRepo(trimmed) -> trimmed
                else -> DEFAULT_TELEMETRY_REPO
            }
            prefs.edit().putString(KEY_TELEMETRY_REPO, toStore).apply()
        }

    var autoReportDiagnostics: Boolean
        get() = prefs.getBoolean(KEY_AUTO_REPORT_DIAGNOSTICS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_REPORT_DIAGNOSTICS, value).apply()
        }

    var geminiBaseUrl: String
        get() = sanitizeHttpsUrl(prefs.getString(KEY_GEMINI_BASE_URL, "") ?: "")
        set(value) {
            val sanitized = sanitizeHttpsUrl(value)
            prefs.edit().putString(KEY_GEMINI_BASE_URL, sanitized).apply()
        }

    var workspacePath: String
        get() {
            val saved = prefs.getString(KEY_WORKSPACE, null)?.trim()
            if (!saved.isNullOrEmpty()) return saved
            val defaultPath = defaultWorkspacePath()
            prefs.edit().putString(KEY_WORKSPACE, defaultPath).apply()
            return defaultPath
        }
        set(value) {
            val trimmed = value.trim()
            val toStore = trimmed.ifEmpty { defaultWorkspacePath() }
            prefs.edit().putString(KEY_WORKSPACE, toStore).apply()
        }

    fun defaultWorkspacePath(): String = File(context.filesDir, "workspace").absolutePath

    fun resolveWritableWorkspace(): File {
        val configured = File(workspacePath)
        if (ensureWritableDir(configured)) return configured
        val fallback = File(context.filesDir, "workspace")
        fallback.mkdirs()
        return fallback
    }

    private fun stringPref(key: String): ReadWriteProperty<Any?, String> =
        object : ReadWriteProperty<Any?, String> {
            override fun getValue(thisRef: Any?, property: KProperty<*>): String =
                prefs.getString(key, "") ?: ""

            override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
                prefs.edit().putString(key, value.trim()).apply()
            }
        }

    private fun ensureWritableDir(dir: File): Boolean {
        return try {
            if (!dir.exists()) dir.mkdirs()
            dir.exists() && dir.isDirectory && dir.canWrite()
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        const val DEFAULT_GITHUB_REPO = "jimone1/antigravity-samsung"
        const val DEFAULT_TELEMETRY_REPO = "jimone1/antigravity-samsung-telemetry"
        const val REMOTE_HUB_URL = "https://antigravity.google.com"

        private const val KEY_AUTH_MODE = "auth_mode"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_BASE_URL = "gemini_base_url"
        private const val KEY_MODEL = "model_override"
        private const val KEY_EFFORT = "reasoning_effort"
        private const val KEY_WORKSPACE = "workspace_path"
        private const val KEY_GITHUB_REPO = "github_repo"
        private const val KEY_TELEMETRY_REPO = "telemetry_repo"
        private const val KEY_AUTO_REPORT_DIAGNOSTICS = "auto_report_diagnostics"
        private const val KEY_GITHUB_PAT = "github_pat"
        private const val KEY_ACTIVE_PROJECT = "active_project"
        private const val KEY_REMOTE_AGENT_MODE = "is_remote_agent_mode"

        private val GITHUB_REPO_REGEX = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")

        fun isValidGithubRepo(raw: String): Boolean {
            val trimmed = raw.trim()
            if (!GITHUB_REPO_REGEX.matches(trimmed)) return false
            val parts = trimmed.split('/')
            return parts.size == 2 &&
                parts[0] != "." && parts[0] != ".." &&
                parts[1] != "." && parts[1] != ".."
        }

        fun isValidBaseUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return true
            return sanitizeHttpsUrl(trimmed).isNotEmpty()
        }

        private fun sanitizeHttpsUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return runCatching {
                val uri = URI(trimmed)
                if (uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
                    trimmed
                } else {
                    ""
                }
            }.getOrDefault("")
        }
    }
}
