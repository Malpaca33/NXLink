package com.nxlink.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.nxlink.app.service.NXLinkDaemonService

class ShareReceiveActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val action = intent?.action
        val uris = ArrayList<Uri>()

        when (action) {
            Intent.ACTION_SEND -> {
                val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (stream != null) {
                    uris.add(stream)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    if (!sharedText.isNullOrEmpty()) {
                        NXLinkDaemonService.sendText(this, sharedText)
                        Toast.makeText(this, "已发送到 Mac 剪贴板", Toast.LENGTH_SHORT).show()
                        finish()
                        return
                    }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }
        }

        if (uris.isNotEmpty()) {
            NXLinkDaemonService.sendUris(this, uris)
            val msg = if (uris.size == 1) "正在隔空投送到 Mac…" else "正在隔空投送 ${uris.size} 个项目到 Mac…"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
