package com.nxlink.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.nxlink.app.notification.NotificationDedupCache
import com.nxlink.app.notification.NotificationPolicy
import com.nxlink.app.notification.OtpExtractor
import com.nxlink.app.protocol.NotificationSyncMessage

class NXNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "NXLinkNotif"
        private const val MAX_TITLE_CHARS = 120
        private const val MAX_BODY_CHARS = 512
        private val dedupCache = NotificationDedupCache(windowMs = 10_000L)

        fun isPermissionGranted(context: Context): Boolean {
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull() ?: return false
            val flat = ComponentName(context, NXNotificationListenerService::class.java).flattenToString()
            val shortFlat = ComponentName(context, NXNotificationListenerService::class.java).flattenToShortString()
            return enabled.split(':').any { it == flat || it == shortFlat }
        }

        fun openPermissionSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (!NXLinkPrefs.notificationSyncEnabled(this)) return

        val pkg = sbn.packageName ?: return
        val notif = sbn.notification ?: return
        val flags = notif.flags
        val isOngoing = sbn.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            (flags and Notification.FLAG_GROUP_SUMMARY) != 0

        val isLowPriority = isLowPriorityNotification(sbn, notif)
        val extras = notif.extras
        val title = (extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)
            ?: extras?.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.trim().orEmpty().take(MAX_TITLE_CHARS)
        val body = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
            ?: notif.tickerText)
            ?.toString()?.trim().orEmpty().take(MAX_BODY_CHARS)

        if (title.isEmpty() && body.isEmpty()) return

        val otpCode = OtpExtractor.extract(title, body)
        val allowed = NXLinkPrefs.allowedNotificationPackages(this)
        if (!NotificationPolicy.shouldForward(pkg, packageName, isOngoing, isLowPriority, otpCode, allowed)) {
            return
        }

        val signature = "$pkg|$title|$body|${otpCode.orEmpty()}"
        if (dedupCache.isDuplicate(signature)) return

        val appName = resolveAppName(pkg)
        val msg = NotificationSyncMessage(
            id = "${sbn.key}:${sbn.postTime}",
            packageName = pkg,
            appName = appName,
            title = title,
            body = body,
            otpCode = otpCode,
            timestampMs = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis(),
            isOtp = otpCode != null
        )
        Log.i(TAG, "转发通知 pkg=$pkg isOtp=${msg.isOtp}")
        NXLinkDaemonService.sendNotificationSync(this, msg)
    }

    private fun isLowPriorityNotification(sbn: StatusBarNotification, notif: Notification): Boolean {
        val ranking = Ranking()
        val hasRanking = runCatching { currentRanking?.getRanking(sbn.key, ranking) == true }.getOrDefault(false)
        if (hasRanking) {
            return ranking.importance <= NotificationManager.IMPORTANCE_MIN
        }
        @Suppress("DEPRECATION")
        return notif.priority < Notification.PRIORITY_LOW
    }

    private fun resolveAppName(pkg: String): String = runCatching {
        val ai = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(ai).toString().trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: pkg
}
