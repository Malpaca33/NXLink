package com.nxlink.app.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.nxlink.app.protocol.NXLinkProtocol
import com.nxlink.app.service.NXLinkDaemonService
import com.nxlink.app.service.NXLinkPrefs

class PushClipboardActivity : Activity() {

    companion object {
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
            if (!selected.isNullOrEmpty()) {
                dispatchText(selected, "已发到 Mac")
            }
            handled = true
            finishSilently()
            return
        }

        handler.postDelayed({
            if (!handled) {
                handled = true
                finishSilently()
            }
        }, 650L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        handler.removeCallbacksAndMessages(null)
        val text = readPrimaryClipboardText()
        if (text.isNullOrEmpty()) {
            Toast.makeText(applicationContext, "剪贴板为空或已被敏感保护拦截", Toast.LENGTH_SHORT).show()
        } else {
            dispatchText(text, "已推送剪贴板到 Mac")
        }
        finishSilently()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun readPrimaryClipboardText(): String? {
        val cm = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
        if (NXLinkPrefs.skipSensitive(this)) {
            val extras = clip.description?.extras
            if (extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false)) return null
        }
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        val text = (item.text ?: item.coerceToText(this))?.toString() ?: return null
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.isEmpty() || raw.size > NXLinkProtocol.INLINE_TEXT_LIMIT) return null
        return text
    }

    private fun dispatchText(text: String, toastMessage: String) {
        if (NXLinkPrefs.masterKeyBytes(this) == null) {
            Toast.makeText(applicationContext, "请先打开 NXLink 配对 Mac", Toast.LENGTH_SHORT).show()
            return
        }
        if (!NXLinkDaemonService.isRunning) {
            NXLinkDaemonService.start(applicationContext)
        }
        NXLinkDaemonService.sendText(applicationContext, text)
        Toast.makeText(applicationContext, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun finishSilently() {
        finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
