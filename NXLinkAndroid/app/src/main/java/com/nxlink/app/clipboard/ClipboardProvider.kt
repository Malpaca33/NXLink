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

/**
 * 剪贴板抽象层。T2 只提供前台实现；T3 会新增 Shizuku / LSPosed 后端，
 * 上层（服务）不得依赖具体实现。
 */
interface ClipboardProvider {
    val backendLabel: String
    fun start(onLocalText: (String) -> Unit)
    fun stop()
    fun applyRemoteText(text: String)
}

/**
 * 前台实现：350ms 轮询 changeCount 等价物（Android 无 changeCount，用内容哈希比对）。
 * 防回环铁律：远端写入前先落 lastAppliedSha256，随后再写系统剪贴板。
 */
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

        // 先落防回环标记，再写系统 API（顺序不可颠倒）。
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

        // 只处理纯文本；图片 / 文件 URI 交给 T4 的高速流通道。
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
            // 内容没变化就不重复处理（Android 无 changeCount，只能靠内容哈希去抖）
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
