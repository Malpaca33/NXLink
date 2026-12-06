package com.nxlink.app.clipboard

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.NXLinkProtocol
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs

class NXLinkAccessibilityService : AccessibilityService() {

    companion object {
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        private const val MIN_PROBE_INTERVAL_MS = 700L
        @Volatile var isServiceConnected = false
            private set
        @Volatile private var lastBroadcastSha: String? = null

        fun isEnabled(context: Context): Boolean {
            if (isServiceConnected) return true
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            val expected = ComponentName(context, NXLinkAccessibilityService::class.java).flattenToString()
            val shortName = ComponentName(context, NXLinkAccessibilityService::class.java).flattenToShortString()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.equals(shortName, ignoreCase = true) }
        }

        fun openSettings(context: Context) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }

        fun noteRemoteAppliedSha(sha: String) {
            lastBroadcastSha = sha
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastProbeMs = 0L
    private var probePending = false
    private var overlayView: View? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
    }

    override fun onDestroy() {
        isServiceConnected = false
        removeOverlay()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !NXLinkDaemonService.isRunning) return
        if (event.packageName?.toString() == packageName) return
        val shouldProbe = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val label = (event.text?.joinToString(" ") ?: "") + " " + (event.contentDescription ?: "")
                label.contains("复制", ignoreCase = true) ||
                    label.contains("拷贝", ignoreCase = true) ||
                    label.contains("copy", ignoreCase = true) ||
                    label.contains("剪切", ignoreCase = true) ||
                    label.contains("cut", ignoreCase = true)
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                val label = event.text?.joinToString(" ") ?: ""
                label.contains("复制", ignoreCase = true) ||
                    label.contains("剪贴板", ignoreCase = true) ||
                    label.contains("copied", ignoreCase = true)
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> true
            else -> false
        }
        if (!shouldProbe) return
        val now = SystemClock.elapsedRealtime()
        if (probePending || now - lastProbeMs < MIN_PROBE_INTERVAL_MS) return
        probePending = true
        handler.postDelayed({
            probePending = false
            lastProbeMs = SystemClock.elapsedRealtime()
            probeClipboardViaOverlay()
        }, 180L)
    }

    private fun probeClipboardViaOverlay() {
        if (overlayView != null) return
        val wm = getSystemService(WindowManager::class.java) ?: return
        val cm = getSystemService(ClipboardManager::class.java) ?: return

        val view = object : View(this) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) {
                    readAndDispatchClip(cm)
                    handler.post { removeOverlay() }
                }
            }
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0f
        }
        runCatching {
            wm.addView(view, params)
            overlayView = view
            handler.postDelayed({ removeOverlay() }, 180L)
        }
    }

    private fun removeOverlay() {
        val v = overlayView ?: return
        overlayView = null
        runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(v) }
    }

    private fun readAndDispatchClip(cm: ClipboardManager) {
        val clip: ClipData = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (NXLinkPrefs.skipSensitive(this)) {
            val extras = clip.description?.extras
            if (extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false)) {
                return
            }
        }
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)
        if (sha == lastBroadcastSha) return
        lastBroadcastSha = sha
        NXLinkDaemonService.sendText(this, text)
    }
}
