package com.nxlink.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.nxlink.app.notification.OtpExtractor
import com.nxlink.app.protocol.NotificationSyncMessage
import com.nxlink.app.service.NXLinkDaemonService
import java.util.UUID

class DebugNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SIMULATE_NOTIFICATION) return
        val pkg = intent.getStringExtra(EXTRA_PACKAGE)?.takeIf { it.isNotBlank() } ?: "com.android.mms"
        val appName = intent.getStringExtra(EXTRA_APP_NAME)?.takeIf { it.isNotBlank() } ?: "短信"
        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "验证码"
        val body = intent.getStringExtra(EXTRA_BODY)?.takeIf { it.isNotBlank() }
            ?: "【NXLink】您的验证码是 849201，5分钟内有效"
        val id = intent.getStringExtra(EXTRA_ID)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val otpCode = OtpExtractor.extract(title, body)
        val msg = NotificationSyncMessage(
            id = id,
            packageName = pkg,
            appName = appName,
            title = title,
            body = body,
            otpCode = otpCode,
            timestampMs = System.currentTimeMillis(),
            isOtp = otpCode != null
        )
        val dispatched = NXLinkDaemonService.sendNotificationSync(context, msg, force = true)
        Log.i(TAG, "模拟通知同步 dispatched=$dispatched id=${msg.id} otp=${msg.otpCode} pkg=${msg.packageName}")
    }

    companion object {
        private const val TAG = "NXLinkDebug"
        const val ACTION_SIMULATE_NOTIFICATION = "com.nxlink.app.DEBUG_SIMULATE_NOTIFICATION"
        const val EXTRA_PACKAGE = "pkg"
        const val EXTRA_APP_NAME = "app"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_ID = "id"
    }
}
