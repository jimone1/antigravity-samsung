package com.antigravity.samsung.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.antigravity.samsung.BuildConfig
import com.antigravity.samsung.runtime.ShellExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.File

sealed class ShizukuState {
    data object NotInstalled : ShizukuState()
    data object NotRunning : ShizukuState()
    data object PermissionDenied : ShizukuState()
    data object Connecting : ShizukuState()
    data class Ready(val uid: Int, val shizukuVersion: Int) : ShizukuState()
    data class Error(val message: String) : ShizukuState()

    fun shortLabel(): String = when (this) {
        is NotInstalled -> "未安装 Shizuku"
        is NotRunning -> "Shizuku 未启动"
        is PermissionDenied -> "Shizuku 待授权"
        is Connecting -> "Shizuku 连接中…"
        is Ready -> "Shizuku uid=$uid"
        is Error -> "Shizuku 异常"
    }
}

object ShizukuBridge {
    private const val REQUEST_CODE_SHIZUKU = 9001
    private const val REBIND_COOLDOWN_MS = 5_000L
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    private val _state = MutableStateFlow<ShizukuState>(ShizukuState.NotRunning)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var service: IShellUserService? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IShellUserService?>? = null

    @Volatile
    private var cachedUserServiceArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var lastRebindMs: Long = 0L

    private val bindMutex = Mutex()
    private var initialized = false

    private fun userServiceArgs(): Shizuku.UserServiceArgs {
        cachedUserServiceArgs?.let { return it }
        val built = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(computeServiceVersion())
        if (appContext != null) {
            cachedUserServiceArgs = built
        }
        return built
    }

    private fun computeServiceVersion(): Int {
        val ctx = appContext
        val lastUpdateTime = if (ctx != null) {
            runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
            }.getOrDefault(0L)
        } else {
            0L
        }
        val mixed = (BuildConfig.VERSION_CODE.toLong() * 31L) xor lastUpdateTime
        val hashed = (mixed xor (mixed ushr 32)).toInt()
        return if (hashed == 0) BuildConfig.VERSION_CODE else hashed
    }

    private fun aliveService(): IShellUserService? {
        val svc = service ?: return null
        return if (runCatching { svc.asBinder().pingBinder() }.getOrDefault(false)) svc else null
    }

    private fun readyStateFor(svc: IShellUserService): ShizukuState.Ready {
        val uid = runCatching { svc.uid }.getOrElse { runCatching { Shizuku.getUid() }.getOrDefault(-1) }
        val ver = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        return ShizukuState.Ready(uid = uid, shizukuVersion = ver)
    }

    private fun completePendingBind(svc: IShellUserService?) {
        val deferred = pendingBind
        pendingBind = null
        deferred?.complete(svc)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                val svc = IShellUserService.Stub.asInterface(binder)
                service = svc
                _state.value = readyStateFor(svc)
                completePendingBind(svc)
            } else {
                service = null
                _state.value = ShizukuState.Error("Invalid Shizuku binder")
                completePendingBind(null)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            completePendingBind(null)
            refreshState()
            if (hasPermission()) {
                val now = System.currentTimeMillis()
                if (now - lastRebindMs >= REBIND_COOLDOWN_MS) {
                    lastRebindMs = now
                    startBind()
                } else {
                    _state.value = ShizukuState.Error("Shizuku service disconnected repeatedly; tap to retry")
                }
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
        if (hasPermission()) {
            startBind()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        completePendingBind(null)
        _state.value = ShizukuState.NotRunning
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    startBind()
                } else {
                    _state.value = ShizukuState.PermissionDenied
                }
            }
        }

    fun init(context: Context) {
        if (initialized) {
            refreshState()
            return
        }
        initialized = true
        appContext = context.applicationContext
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshState()
        if (hasPermission()) {
            startBind()
        }
    }

    fun isShizukuAppInstalled(): Boolean {
        val ctx = appContext ?: return false
        return try {
            ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isBinderReady(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun hasPermissionUnchecked(): Boolean = runCatching {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun hasPermission(): Boolean = isBinderReady() && hasPermissionUnchecked()

    fun refreshState() {
        aliveService()?.let { svc ->
            _state.value = readyStateFor(svc)
            return
        }
        if (!isBinderReady()) {
            _state.value = if (isShizukuAppInstalled()) {
                ShizukuState.NotRunning
            } else {
                ShizukuState.NotInstalled
            }
            return
        }
        if (!hasPermissionUnchecked()) {
            _state.value = ShizukuState.PermissionDenied
            return
        }
        if (_state.value !is ShizukuState.Connecting) {
            _state.value = ShizukuState.Connecting
        }
    }

    fun requestPermission(): Boolean {
        if (!isBinderReady()) {
            refreshState()
            return false
        }
        if (hasPermissionUnchecked()) {
            startBind()
            return true
        }
        return try {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        } catch (t: Throwable) {
            _state.value = ShizukuState.Error(t.message ?: "Permission request failed")
            false
        }
    }

    private fun startBind(): Boolean {
        if (!hasPermission()) {
            refreshState()
            return false
        }
        aliveService()?.let { svc ->
            _state.value = readyStateFor(svc)
            completePendingBind(svc)
            return true
        }
        _state.value = ShizukuState.Connecting
        return try {
            Shizuku.bindUserService(userServiceArgs(), serviceConnection)
            true
        } catch (t: Throwable) {
            _state.value = ShizukuState.Error(t.message ?: "bindUserService failed")
            completePendingBind(null)
            false
        }
    }

    private suspend fun ensureConnected(timeoutMs: Long = 8_000L): IShellUserService? {
        aliveService()?.let { return it }
        if (!hasPermission()) {
            refreshState()
            return null
        }

        return bindMutex.withLock {
            aliveService()?.let { return@withLock it }
            val deferred = CompletableDeferred<IShellUserService?>()
            pendingBind = deferred
            try {
                if (!startBind()) {
                    return@withLock null
                }
                withTimeoutOrNull(timeoutMs) { deferred.await() }
            } finally {
                if (pendingBind === deferred) {
                    pendingBind = null
                }
            }
        }
    }

    suspend fun exec(
        command: String,
        cwd: String? = null,
        timeoutSeconds: Int = 30
    ): ShellExecutionResult = withContext(Dispatchers.IO) {
        val svc = ensureConnected()
            ?: return@withContext ShellExecutionResult.failure(buildUnavailableReason())

        try {
            parseShellJson(svc.execJson(command, cwd ?: "", timeoutSeconds))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: DeadObjectException) {
            service = null
            refreshState()
            ShellExecutionResult.failure("Shizuku service died: ${e.message}")
        } catch (t: Throwable) {
            ShellExecutionResult.failure("Shizuku IPC error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    suspend fun installApk(
        apkFile: File,
        expectedSha256: String,
        allowDowngrade: Boolean = false
    ): ShellExecutionResult = withContext(Dispatchers.IO) {
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) {
            return@withContext ShellExecutionResult.failure("APK file not found or empty: ${apkFile.absolutePath}")
        }
        val cleanSha = expectedSha256.trim().lowercase(java.util.Locale.US)
        if (cleanSha.length != 64 || !cleanSha.all { it in '0'..'9' || it in 'a'..'f' }) {
            return@withContext ShellExecutionResult.failure("Invalid expectedSha256 for APK install")
        }
        val svc = ensureConnected()
            ?: return@withContext ShellExecutionResult.failure(buildUnavailableReason())

        try {
            ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                parseShellJson(svc.installApkFromFd(pfd, apkFile.length(), cleanSha, allowDowngrade))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: DeadObjectException) {
            service = null
            refreshState()
            ShellExecutionResult.failure("Shizuku service died during APK install: ${e.message}")
        } catch (t: Throwable) {
            ShellExecutionResult.failure("Shizuku APK install IPC error: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun parseShellJson(rawJson: String): ShellExecutionResult {
        val obj = JSONObject(rawJson)
        return ShellExecutionResult(
            exitCode = obj.optInt("exitCode", -1),
            stdout = obj.optString("stdout", ""),
            stderr = obj.optString("stderr", ""),
            timedOut = obj.optBoolean("timedOut", false),
            durationMs = obj.optLong("durationMs", 0L),
            uid = obj.optInt("uid", -1)
        )
    }

    private fun buildUnavailableReason(): String = when (val s = _state.value) {
        is ShizukuState.NotInstalled ->
            "Shizuku app is not installed on this Samsung device. Install Shizuku and start it via Wireless Debugging."
        is ShizukuState.NotRunning ->
            "Shizuku service is not running. Open Shizuku and start it via Wireless Debugging (ADB)."
        is ShizukuState.PermissionDenied ->
            "Shizuku permission has not been granted to Antigravity Samsung yet. Tap 'Authorize Shizuku' in the app."
        is ShizukuState.Connecting ->
            "Timed out binding Shizuku UserService. Check Shizuku app status and retry."
        is ShizukuState.Error ->
            "Shizuku error: ${s.message}"
        is ShizukuState.Ready ->
            "Shizuku service disconnected unexpectedly."
    }
}
