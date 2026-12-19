package com.antigravity.samsung.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.antigravity.samsung.R
import com.antigravity.samsung.databinding.ActivityMiniAppBinding
import com.antigravity.samsung.runtime.AgyRuntimeManager
import com.antigravity.samsung.runtime.AuthStatus
import com.antigravity.samsung.runtime.DiagnosticLog
import com.antigravity.samsung.runtime.PluginStore
import com.antigravity.samsung.runtime.SessionState
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.util.Locale

class MiniAppActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMiniAppBinding
    private lateinit var slug: String
    private lateinit var appOriginHost: String
    private var activePromptDialog: AlertDialog? = null
    private var lastPromptDismissMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMiniAppBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()

        val rawSlug = intent.getStringExtra(EXTRA_SLUG).orEmpty().trim()
        if (!PluginStore.SLUG_REGEX.matches(rawSlug)) {
            Toast.makeText(this, "无效的 Mini-App 标识", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        slug = rawSlug
        appOriginHost = originHostFor(slug)

        val spec = AgyRuntimeManager.pluginStore.miniApps.value.firstOrNull { it.slug == slug }
        binding.tvMiniAppTitle.text = spec?.title?.ifBlank { slug } ?: slug

        setupActions()
        setupSandboxedWebView()

        val indexFile = AgyRuntimeManager.pluginStore.resolveMiniAppFile(slug, "index.html")
        if (indexFile == null || !indexFile.isFile) {
            showError("找不到本地面板文件：$slug/index.html")
        } else {
            binding.webViewMiniApp.loadUrl(entryUrl())
        }
    }

    override fun onDestroy() {
        activePromptDialog?.dismiss()
        activePromptDialog = null

        val wv = if (::binding.isInitialized) binding.webViewMiniApp else null
        if (wv != null) {
            wv.stopLoading()
            wv.removeJavascriptInterface(JS_BRIDGE_NAME)
            wv.webChromeClient = null
            wv.webViewClient = WebViewClient()
            wv.removeAllViews()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        super.onDestroy()
    }

    private fun entryUrl(): String = "https://$appOriginHost/$slug/index.html"

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.miniAppRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
    }

    private fun setupActions() {
        binding.btnMiniAppBack.setOnClickListener { finish() }

        binding.tvMiniAppError.setOnClickListener {
            it.visibility = View.GONE
        }

        binding.btnMiniAppReload.setOnClickListener {
            binding.tvMiniAppError.visibility = View.GONE
            if (binding.webViewMiniApp.url.isNullOrBlank()) {
                binding.webViewMiniApp.loadUrl(entryUrl())
            } else {
                binding.webViewMiniApp.reload()
            }
        }

        binding.btnMiniAppDelete.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("删除本地面板？")
                .setMessage("确认删除 Mini-App「${binding.tvMiniAppTitle.text}」($slug)？此操作无法撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    AgyRuntimeManager.pluginStore.deleteMiniApp(slug)
                    Toast.makeText(this, "已删除面板 $slug", Toast.LENGTH_SHORT).show()
                    finish()
                }
                .show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupSandboxedWebView() {
        val wv = binding.webViewMiniApp
        wv.setBackgroundColor(ContextCompat.getColor(this, R.color.bg_canvas))

        runCatching {
            CookieManager.getInstance().setAcceptCookie(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        }
        runCatching {
            ServiceWorkerController.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(
                        request: WebResourceRequest
                    ): WebResourceResponse = blockedResponse()
                }
            )
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null &&
                    consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR
                ) {
                    DiagnosticLog.log(
                        "MINIAPP:$slug",
                        "JS error (L${consoleMessage.lineNumber()}): ${consoleMessage.message()?.take(300)}"
                    )
                }
                return false
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url
                if (extractAllowedRelPath(uri) != null) {
                    return false
                }
                showError("已拦截沙盒外跳转（点击关闭）：${uri?.toString()?.take(120) ?: "unknown"}")
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse {
                val relPath = extractAllowedRelPath(request?.url)
                    ?: return blockedResponse()

                if (isBlockedMetaPath(relPath)) {
                    return blockedResponse()
                }

                val file = AgyRuntimeManager.pluginStore.resolveMiniAppFile(slug, relPath)
                if (file == null || !file.isFile) {
                    return notFoundResponse()
                }
                if (file.name.equals("meta.json", ignoreCase = true)) {
                    return blockedResponse()
                }

                return try {
                    val mime = mimeTypeFor(file.name)
                    val encoding = if (mime.startsWith("image/") && mime != "image/svg+xml") {
                        null
                    } else {
                        "utf-8"
                    }
                    WebResourceResponse(
                        mime,
                        encoding,
                        200,
                        "OK",
                        mapOf(
                            "Content-Security-Policy" to STRICT_CSP,
                            "X-Content-Type-Options" to "nosniff",
                            "Cache-Control" to "no-store"
                        ),
                        FileInputStream(file)
                    )
                } catch (_: Throwable) {
                    notFoundResponse()
                }
            }
        }

        wv.addJavascriptInterface(SamsungMiniAppBridge(), JS_BRIDGE_NAME)
    }

    private fun extractAllowedRelPath(uri: Uri?): String? {
        if (uri == null) return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null || !uri.encodedUserInfo.isNullOrEmpty()) return null
        if (!uri.host.equals(appOriginHost, ignoreCase = true)) return null
        if (uri.port != -1) return null

        val path = uri.path ?: return null
        val prefix = "/$slug/"
        val relPath = when {
            path == "/$slug" -> "index.html"
            path.startsWith(prefix) -> path.removePrefix(prefix).ifEmpty { "index.html" }
            else -> return null
        }
        return relPath
    }

    private fun isBlockedMetaPath(relPath: String): Boolean {
        val cleaned = relPath.trimStart('/')
        return cleaned.equals("meta.json", ignoreCase = true) ||
            cleaned.endsWith("/meta.json", ignoreCase = true)
    }

    private fun mimeTypeFor(fileName: String): String {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".svg") -> "image/svg+xml"
            else -> "text/plain"
        }
    }

    private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Forbidden",
        mapOf("Content-Security-Policy" to STRICT_CSP),
        ByteArrayInputStream(ByteArray(0))
    )

    private fun notFoundResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        404,
        "Not Found",
        mapOf("Content-Security-Policy" to STRICT_CSP),
        ByteArrayInputStream("Not Found".toByteArray(Charsets.UTF_8))
    )

    private fun showError(message: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                binding.tvMiniAppError.text = message
                binding.tvMiniAppError.visibility = View.VISIBLE
            }
        }
    }

    private fun sanitizeBridgePrompt(raw: String): Pair<String, String> {
        val stripped = buildString(raw.length) {
            for (ch in raw) {
                val isBidi = ch in '\u202A'..'\u202E' ||
                    ch in '\u2066'..'\u2069' ||
                    ch == '\u200E' || ch == '\u200F' || ch == '\u061C'
                val isDisallowedControl = (ch < ' ' && ch != '\n' && ch != '\r' && ch != '\t') ||
                    ch == '\u007F'
                if (!isBidi && !isDisallowedControl) {
                    append(ch)
                }
            }
        }
        val cleanPrompt = stripped.trim().take(MAX_JS_PROMPT_CHARS)
        val normalizedNewlines = cleanPrompt
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val displayBody = normalizedNewlines
            .trimStart()
            .replace("\n", " ↵ ")
            .ifEmpty { "(空白内容)" }
        val preview = "[共 ${cleanPrompt.length} 字符]\n$displayBody"
        return cleanPrompt to preview
    }

    private inner class SamsungMiniAppBridge {
        @JavascriptInterface
        fun sendPrompt(prompt: String?) {
            val (cleanPrompt, displayPreview) = sanitizeBridgePrompt(prompt.orEmpty())
            if (cleanPrompt.isEmpty()) return

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (activePromptDialog?.isShowing == true) return@runOnUiThread
                if (SystemClock.elapsedRealtime() - lastPromptDismissMs < PROMPT_COOLDOWN_MS) {
                    return@runOnUiThread
                }

                val dialog = MaterialAlertDialogBuilder(this@MiniAppActivity)
                    .setTitle("Mini-App 请求发送指令")
                    .setMessage("Mini-App 请求发送以下指令给 Antigravity：\n\n$displayPreview")
                    .setNegativeButton("拒绝", null)
                    .setPositiveButton("允许发送") { _, _ ->
                        when {
                            AgyRuntimeManager.authStatus.value is AuthStatus.SignedOut -> {
                                Toast.makeText(
                                    this@MiniAppActivity,
                                    "请先在「权限 / 登录」中完成 Google 登录或配置 API Key",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            AgyRuntimeManager.sessionState.value is SessionState.Thinking -> {
                                Toast.makeText(
                                    this@MiniAppActivity,
                                    "Antigravity 正在处理上一条任务，请等待完成后再发送",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            else -> {
                                AgyRuntimeManager.sendUserMessage(cleanPrompt)
                                finish()
                            }
                        }
                    }
                    .create()

                dialog.setOnDismissListener {
                    if (activePromptDialog === dialog) {
                        activePromptDialog = null
                        lastPromptDismissMs = SystemClock.elapsedRealtime()
                    }
                }
                activePromptDialog = dialog
                dialog.show()
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }

    companion object {
        private const val EXTRA_SLUG = "mini_app_slug"
        private const val MINIAPP_BASE_DOMAIN = "miniapp.local"
        private const val JS_BRIDGE_NAME = "SamsungMiniApp"
        private const val MAX_JS_PROMPT_CHARS = 2000
        private const val PROMPT_COOLDOWN_MS = 400L
        private const val STRICT_CSP =
            "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data:; font-src 'self' data:; connect-src 'none'; frame-src 'none'; " +
            "object-src 'none'; worker-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

        private fun originHostFor(slug: String): String =
            "${slug.replace("_", "--")}.$MINIAPP_BASE_DOMAIN"

        fun launch(context: Context, slug: String) {
            val cleanSlug = slug.trim()
            if (!PluginStore.SLUG_REGEX.matches(cleanSlug)) {
                Toast.makeText(context, "无效的 Mini-App 标识：$cleanSlug", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(context, MiniAppActivity::class.java).apply {
                putExtra(EXTRA_SLUG, cleanSlug)
            }
            context.startActivity(intent)
        }
    }
}
