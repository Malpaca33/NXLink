package com.nxlink.app.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.TileService
import com.nxlink.app.ui.QuickSendActivity

class SendTileService : TileService() {

    override fun onClick() {
        val intent = Intent(this, QuickSendActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        startActivityAndCollapse(pending)
    }
}
