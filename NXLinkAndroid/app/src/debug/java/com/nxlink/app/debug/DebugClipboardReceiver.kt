package com.nxlink.app.debug

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log

class DebugClipboardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)

        when (intent.action) {
            ACTION_SET -> {
                val text = intent.getStringExtra("text") ?: return
                clipboard.setPrimaryClip(ClipData.newPlainText("NXLinkDebug", text))
                Log.i(TAG, "写入剪贴板：$text")
            }

            ACTION_GET -> {
                val current = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.text?.toString()
                Log.i(TAG, "当前剪贴板：${current ?: "<空/无权限>"}")
            }
        }
    }

    companion object {
        private const val TAG = "NXLinkDebug"
        const val ACTION_SET = "com.nxlink.app.DEBUG_SET_CLIP"
        const val ACTION_GET = "com.nxlink.app.DEBUG_GET_CLIP"
    }
}
