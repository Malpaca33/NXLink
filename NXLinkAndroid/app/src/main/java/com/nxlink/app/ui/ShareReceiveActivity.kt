package com.nxlink.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.nxlink.app.service.NXLinkDaemonService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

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

        if (uris.isEmpty()) {
            val clip = intent?.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
        }

        if (uris.isEmpty() && action == Intent.ACTION_SEND) {
            val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrEmpty()) {
                NXLinkDaemonService.sendText(this, sharedText)
                Toast.makeText(this, "已发送到 Mac 剪贴板", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
        }

        if (uris.isEmpty()) {
            finish()
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val stageDir = File(cacheDir, "share_stage/${UUID.randomUUID()}").apply { mkdirs() }
            val stagedUris = ArrayList<Uri>()
            uris.forEachIndexed { idx, uri ->
                val name = queryDisplayName(uri) ?: "share_${System.currentTimeMillis()}_$idx"
                val safeName = name.replace('/', '_').replace('\\', '_')
                val dest = File(stageDir, "${idx}_$safeName")
                val ok = runCatching {
                    val stream = if (uri.scheme == "file" && uri.path != null) {
                        java.io.FileInputStream(File(uri.path!!))
                    } else {
                        contentResolver.openInputStream(uri)
                    }
                    stream?.use { input ->
                        BufferedOutputStream(FileOutputStream(dest), 65_536).use { out ->
                            input.copyTo(out, 65_536)
                        }
                        true
                    } ?: false
                }.getOrDefault(false)
                if (ok && dest.length() >= 0L) {
                    stagedUris.add(Uri.fromFile(dest))
                }
            }
            if (stagedUris.isEmpty()) {
                runCatching { stageDir.deleteRecursively() }
            }

            withContext(Dispatchers.Main) {
                if (stagedUris.isNotEmpty()) {
                    NXLinkDaemonService.sendUris(this@ShareReceiveActivity, stagedUris)
                    val openMain = Intent(this@ShareReceiveActivity, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(openMain)
                } else {
                    Toast.makeText(this@ShareReceiveActivity, "无法读取所选文件", Toast.LENGTH_SHORT).show()
                }
                finish()
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file" && uri.path != null) {
            return File(uri.path!!).name.takeIf { it.isNotBlank() }
        }
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else null
            }
        }.getOrNull()
    }
}
