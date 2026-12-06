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
        private const val SELF_OVERLAY_QUIET_MS = 500L
        @Volatile var isServiceConnected = false
            private set
        @Volatile private var instance: NXLinkAccessibilityService? = null
        @Volatile private var lastBroadcastSha: String? = null

        fun requestProbe(force: Boolean = false): Boolean {
            val svc = instance ?: return false
            svc.handler.post { svc.probeClipboardViaOverlay(force) }
            return true
        }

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
    private var overlayView: View? = null
    private var ignoreEventsUntilMs = 0L
    private val probeRunnable = Runnable { probeClipboardViaOverlay(force = false) }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceConnected = true
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        isServiceConnected = false
        removeOverlay()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !NXLinkDaemonService.isRunning) return
        val now = SystemClock.elapsedRealtime()
        if (now < ignoreEventsUntilMs || overlayView != null) return
        val pkg = event.packageName?.toString() ?: ""
        if (pkg == packageName) return
        val pkgLower = pkg.lowercase()
        if (pkgLower.contains("inputmethod") || pkgLower.endsWith("ime") || pkgLower.contains("keyboard")) return
        val cls = event.className?.toString() ?: ""
        if (cls.contains("EditText", ignoreCase = true) || cls.contains("InputMethod", ignoreCase = true)) return
        val delayMs = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> 240L
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> 420L
            else -> return
        }
        handler.removeCallbacks(probeRunnable)
        handler.postDelayed(probeRunnable, delayMs)
    }

    private fun probeClipboardViaOverlay(force: Boolean = false) {
        if (overlayView != null) return
        val wm = getSystemService(WindowManager::class.java) ?: return
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        ignoreEventsUntilMs = SystemClock.elapsedRealtime() + SELF_OVERLAY_QUIET_MS

        val view = object : View(this) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus) {
                    readAndDispatchClip(cm, force)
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
            handler.postDelayed({ removeOverlay() }, 350L)
        }
    }

    private fun removeOverlay() {
        val v = overlayView ?: return
        overlayView = null
        ignoreEventsUntilMs = SystemClock.elapsedRealtime() + SELF_OVERLAY_QUIET_MS
        runCatching { getSystemService(WindowManager::class.java)?.removeViewImmediate(v) }
    }

    private fun readAndDispatchClip(cm: ClipboardManager, force: Boolean = false) {
        val clip: ClipData = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (NXLinkPrefs.skipSensitive(this)) {
            val extras = clip.description?.extras
            if (extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false)) {
                return
            }
        }
        if (clip.itemCount == 0) return
        val item = clip.getItemAt(0)
        val text = (item.text ?: item.coerceToText(this))?.toString() ?: return
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return
        val sha = CryptoEngine.sha256Hex(raw)
        if (!force && sha == lastBroadcastSha) return
        lastBroadcastSha = sha
        NXLinkDaemonService.sendText(this, text)
    }
}
