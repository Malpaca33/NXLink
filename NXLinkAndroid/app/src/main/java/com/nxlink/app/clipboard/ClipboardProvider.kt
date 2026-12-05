package com.nxlink.app.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.NXLinkProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

interface ClipboardProvider {
    val backendLabel: String
    fun start(onLocalText: (String) -> Unit)
    fun stop()
    fun applyRemoteText(text: String)
}

class ForegroundClipboardProvider(private val context: Context) : ClipboardProvider {

    override val backendLabel: String = "前台模式（仅 App 在前台时可读系统剪贴板）"

    private val clipboardManager: ClipboardManager =
        context.getSystemService(ClipboardManager::class.java)

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()

    private var lastAppliedSha256: String? = null
    private var lastSentSha256: String? = null
    private var lastObservedSha256: String? = null
    private var pollJob: Job? = null
    private var running = false

    companion object {
        private const val TAG = "NXLinkClip"
    }

    override fun start(onLocalText: (String) -> Unit) {
        if (running) return
        running = true
        pollJob = scope.launch {
            while (isActive) {
                runCatching { poll(onLocalText) }
                    .onFailure { Log.w(TAG, "轮询剪贴板失败", it) }
                delay(NXLinkProtocol.CLIP_POLL_INTERVAL_MS)
            }
        }
        Log.i(TAG, "剪贴板轮询已启动，间隔 ${NXLinkProtocol.CLIP_POLL_INTERVAL_MS}ms")
    }

    override fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null
        Log.i(TAG, "剪贴板轮询已停止")
    }

    override fun applyRemoteText(text: String) {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)

        synchronized(lock) { lastAppliedSha256 = sha }

        handler.post {
            try {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("NXLink", text))
                Log.i(TAG, "已写入本机剪贴板 ${raw.size} 字节")
            } catch (error: Exception) {
                Log.e(TAG, "写入剪贴板失败", error)
            }
        }
    }

    private fun poll(onLocalText: (String) -> Unit) {
        if (!running) return
        val clip = clipboardManager.primaryClip ?: return
        if (clip.itemCount == 0) return
        val item = clip.getItemAt(0)

        if (item.text == null) return
        val text = item.text.toString()
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty()) return
        if (raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) {
            Log.i(TAG, "剪贴板文本 ${raw.size} 字节超过内联上限，跳过")
            return
        }

        val sha = CryptoEngine.sha256Hex(raw)
        synchronized(lock) {
            if (sha == lastObservedSha256) return
            lastObservedSha256 = sha
            if (sha == lastAppliedSha256) {
                Log.i(TAG, "命中 lastAppliedSha256 防回环锁，丢弃")
                return
            }
            if (sha == lastSentSha256) return
            lastSentSha256 = sha
        }
        onLocalText(text)
    }
}


object ShizukuBridge {

    const val REQUEST_CODE = 4242

    fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isAuthorized(): Boolean = isRunning() && runCatching {
        Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission() {
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
    }

    fun readPrimaryText(context: Context): String? {
        val service = clipboardService()
        if (service == null) {
            android.util.Log.w("NXLinkShizuku", "clipboardService=null authorized=" + isAuthorized() + " running=" + isRunning())
            return null
        }
        val method = service.javaClass.methods.firstOrNull { it.name == "getPrimaryClip" } ?: return null
        val args = method.parameterTypes.mapIndexed { index, type ->
            when {
                type == String::class.java -> if (index == 0) context.packageName else null
                type == Int::class.javaPrimitiveType -> 0
                type == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }.toTypedArray()
        val clip = try {
            method.invoke(service, *args) as? ClipData
        } catch (t: Throwable) {
            android.util.Log.e("NXLinkShizuku", "invoke " + method.name + " failed", t)
            return null
        }
        if (clip == null) {
            android.util.Log.w("NXLinkShizuku", "clip=null method=" + method.name + " params=" + method.parameterTypes.joinToString { it.simpleName })
            return null
        }
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).text?.toString()
    }

    private fun clipboardService(): Any? = runCatching {
        val binder = SystemServiceHelper.getSystemService("clipboard") ?: return@runCatching null
        val stub = Class.forName("android.content.IClipboard\$Stub")
        stub.getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, ShizukuBinderWrapper(binder))
    }.getOrNull()
}

class ShizukuClipboardProvider(private val context: Context) : ClipboardProvider {

    override val backendLabel: String = "系统级（后台也能同步）"

    private val clipboardManager: ClipboardManager =
        context.getSystemService(ClipboardManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()

    private var lastAppliedSha256: String? = null
    private var lastSentSha256: String? = null
    private var lastObservedSha256: String? = null
    private var pollJob: Job? = null

    override fun start(onLocalText: (String) -> Unit) {
        if (pollJob != null) return
        pollJob = scope.launch {
            while (isActive) {
                runCatching { poll(onLocalText) }
                delay(NXLinkProtocol.CLIP_POLL_INTERVAL_MS)
            }
        }
    }

    override fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun applyRemoteText(text: String) {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)
        synchronized(lock) { lastAppliedSha256 = sha }
        handler.post {
            runCatching {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("NXLink", text))
            }
        }
    }

    private fun poll(onLocalText: (String) -> Unit) {
        val text = ShizukuBridge.readPrimaryText(context) ?: return
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)

        synchronized(lock) {
            if (sha == lastObservedSha256) return
            lastObservedSha256 = sha
            if (sha == lastAppliedSha256) return
            if (sha == lastSentSha256) return
            lastSentSha256 = sha
        }
        onLocalText(text)
    }
}
