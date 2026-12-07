package com.nxlink.app.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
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
    val isBackgroundCapable: Boolean
    fun start(onLocalText: (String) -> Unit, onBackendChanged: (String, Boolean) -> Unit = { _, _ -> })
    fun stop()
    fun applyRemoteText(text: String)
    fun readCurrentText(): String?
    fun syncForegroundNow()
}

class SmartClipboardProvider(
    private val context: Context,
    private val pauseWhenScreenOff: () -> Boolean,
    private val skipSensitive: () -> Boolean
) : ClipboardProvider {

    companion object {
        private const val TAG = "NXLinkClip"
        private const val DESCRIPTOR = "android.content.IClipboard"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        private const val TX_GET_PRIMARY_CLIP = 4
        private const val POLL_ACTIVE_MS = 350L
        private const val POLL_SCREEN_OFF_MS = 1500L
        private const val POLL_SHIZUKU_CHECK_MS = 3000L
    }

    private val clipboardManager: ClipboardManager =
        context.getSystemService(ClipboardManager::class.java)
    private val powerManager: PowerManager =
        context.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile private var running = false
    @Volatile private var shizukuActive = false
    @Volatile private var cachedBinder: IBinder? = null
    @Volatile private var parcelVariant: Int = -1
    @Volatile private var shizukuFailStreak = 0

    private var lastAppliedSha: String? = null
    private var lastSentSha: String? = null
    private var lastObservedSha: String? = null
    private var pollJob: Job? = null
    @Volatile private var onLocalTextCallback: ((String) -> Unit)? = null

    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!running || shizukuActive) return@OnPrimaryClipChangedListener
        val cb = onLocalTextCallback ?: return@OnPrimaryClipChangedListener
        scope.launch {
            runCatching { processClip(readViaForeground(), cb) }
                .onFailure { Log.w(TAG, "clipChangedListener error", it) }
        }
    }

    override val backendLabel: String
        get() = if (shizukuActive) "后台全局同步" else "前台模式"

    override val isBackgroundCapable: Boolean
        get() = shizukuActive

    override fun start(
        onLocalText: (String) -> Unit,
        onBackendChanged: (String, Boolean) -> Unit
    ) {
        if (running) return
        running = true
        shizukuFailStreak = 0
        onLocalTextCallback = onLocalText

        mainHandler.post {
            runCatching { clipboardManager.addPrimaryClipChangedListener(clipChangedListener) }
        }

        val initialShizuku = ShizukuBridge.isAuthorized()
        shizukuActive = initialShizuku
        onBackendChanged(backendLabel, shizukuActive)

        pollJob = scope.launch {
            while (isActive && running) {
                val screenOn = runCatching { powerManager.isInteractive }.getOrDefault(true)
                if (!screenOn && pauseWhenScreenOff()) {
                    delay(POLL_SCREEN_OFF_MS)
                    continue
                }

                val canUseShizuku = ShizukuBridge.isAuthorized()
                if (canUseShizuku != shizukuActive) {
                    if (!canUseShizuku) {
                        cachedBinder = null
                        shizukuActive = false
                        onBackendChanged(backendLabel, false)
                    } else if (shizukuFailStreak < 5) {
                        shizukuActive = true
                        onBackendChanged(backendLabel, true)
                    }
                }

                if (shizukuActive) {
                    runCatching { pollShizukuOnce(onLocalText, onBackendChanged) }
                        .onFailure { Log.w(TAG, "pollShizukuOnce error", it) }
                    delay(POLL_ACTIVE_MS)
                } else {
                    delay(POLL_SHIZUKU_CHECK_MS)
                }
            }
        }
    }

    override fun stop() {
        running = false
        onLocalTextCallback = null
        pollJob?.cancel()
        pollJob = null
        cachedBinder = null
        mainHandler.post {
            runCatching { clipboardManager.removePrimaryClipChangedListener(clipChangedListener) }
        }
    }

    override fun syncForegroundNow() {
        if (!running || shizukuActive) return
        val cb = onLocalTextCallback ?: return
        scope.launch {
            runCatching { processClip(readViaForeground(), cb) }
                .onFailure { Log.w(TAG, "syncForegroundNow error", it) }
        }
    }

    override fun applyRemoteText(text: String) {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)
        synchronized(lock) {
            lastAppliedSha = sha
            lastObservedSha = sha
        }
        val clip = ClipData.newPlainText("NXLink", text)
        mainHandler.post {
            runCatching { clipboardManager.setPrimaryClip(clip) }
                .onFailure { Log.w(TAG, "setPrimaryClip failed: ${it.message}") }
        }
    }

    override fun readCurrentText(): String? {
        val clip = readClipData() ?: return null
        if (skipSensitive() && isClipSensitive(clip)) return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).text?.toString()?.takeIf { it.isNotEmpty() }
    }

    private fun pollShizukuOnce(
        onLocalText: (String) -> Unit,
        onBackendChanged: (String, Boolean) -> Unit
    ) {
        val shizukuClip = readViaShizuku()
        if (shizukuClip != null) {
            shizukuFailStreak = 0
            processClip(shizukuClip, onLocalText)
            return
        }
        if (!ShizukuBridge.isAuthorized() || shizukuFailStreak >= 5) {
            cachedBinder = null
            shizukuActive = false
            onBackendChanged(backendLabel, false)
        }
    }

    private fun processClip(clip: ClipData?, onLocalText: (String) -> Unit) {
        if (clip == null) return
        if (skipSensitive() && isClipSensitive(clip)) return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return

        val sha = CryptoEngine.sha256Hex(raw)
        synchronized(lock) {
            if (sha == lastObservedSha) return
            lastObservedSha = sha
            if (sha == lastAppliedSha) return
            if (sha == lastSentSha) return
            lastSentSha = sha
        }
        onLocalText(text)
    }

    private fun isClipSensitive(clip: ClipData): Boolean {
        val extras = clip.description?.extras ?: return false
        return extras.getBoolean(EXTRA_IS_SENSITIVE, false)
    }

    private fun readClipData(): ClipData? =
        if (ShizukuBridge.isAuthorized()) readViaShizuku() ?: readViaForeground()
        else readViaForeground()

    private fun readViaForeground(): ClipData? =
        runCatching { clipboardManager.primaryClip }.getOrNull()

    private fun readViaShizuku(): ClipData? {
        val binder = getOrCreateShizukuBinder() ?: return null
        val variantsToTry = if (parcelVariant >= 0) intArrayOf(parcelVariant) else intArrayOf(0, 1, 2)
        for (variant in variantsToTry) {
            val result = transactGetPrimaryClip(binder, variant)
            if (result.first) {
                parcelVariant = variant
                shizukuFailStreak = 0
                return result.second
            }
        }
        cachedBinder = null
        shizukuFailStreak += 1
        return null
    }

    private fun transactGetPrimaryClip(binder: IBinder, variant: Int): Pair<Boolean, ClipData?> {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            when (variant) {
                0 -> {
                    data.writeString(SHELL_PACKAGE)
                    data.writeInt(0)
                    data.writeInt(0)
                }
                1 -> {
                    data.writeString(SHELL_PACKAGE)
                    data.writeString(null)
                    data.writeInt(0)
                    data.writeInt(0)
                }
                else -> {
                    data.writeString(SHELL_PACKAGE)
                    data.writeInt(0)
                }
            }
            val ok = binder.transact(TX_GET_PRIMARY_CLIP, data, reply, 0)
            if (!ok) return false to null
            reply.readException()
            val clip = if (reply.readInt() != 0) {
                ClipData.CREATOR.createFromParcel(reply)
            } else {
                null
            }
            true to clip
        } catch (t: Throwable) {
            Log.d(TAG, "Shizuku parcel variant $variant failed: ${t.message}")
            false to null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun getOrCreateShizukuBinder(): IBinder? {
        cachedBinder?.let { if (it.isBinderAlive) return it }
        val raw = SystemServiceHelper.getSystemService("clipboard") ?: return null
        val wrapped = ShizukuBinderWrapper(raw)
        cachedBinder = wrapped
        return wrapped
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
}
