package com.nxlink.app.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import com.nxlink.app.service.NXLinkDaemonService

class QuickSendActivity : Activity() {

    private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDimAmount(0f)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || sent) return
        sent = true
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        if (!text.isNullOrEmpty()) {
            startForegroundService(
                Intent(this, NXLinkDaemonService::class.java)
                    .setAction(NXLinkDaemonService.ACTION_SEND_CLIP)
                    .putExtra(NXLinkDaemonService.EXTRA_CLIP_TEXT, text)
            )
        }
        finish()
    }
}
