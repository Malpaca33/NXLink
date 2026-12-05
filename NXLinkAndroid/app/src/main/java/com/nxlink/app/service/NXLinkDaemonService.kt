package com.nxlink.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.clipboard.ClipboardProvider
import com.nxlink.app.clipboard.ForegroundClipboardProvider
import com.nxlink.app.clipboard.ShizukuBridge
import com.nxlink.app.clipboard.ShizukuClipboardProvider
import com.nxlink.app.protocol.CryptoEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class RecentClip(val direction: String, val preview: String, val time: String)

object DaemonState {
    val state = MutableStateFlow(BleProximityClient.LinkState.IDLE)
    val rssi = MutableStateFlow<Int?>(null)
    val peerName = MutableStateFlow<String?>(null)
    val lastSync = MutableStateFlow<String?>(null)
    val lastPreview = MutableStateFlow<String?>(null)
    val lastDirection = MutableStateFlow<String?>(null)
    val recent = MutableStateFlow<List<RecentClip>>(emptyList())
    val logs = MutableStateFlow<List<String>>(emptyList())
    val backend = MutableStateFlow("未启动")

    fun log(line: String) {
        logs.value = (logs.value + line).takeLast(80)
    }
}

object NXLinkPrefs {

    private const val FILE = "nxlink_prefs"
    private const val KEY_MASTER = "master_key_b64"
    private const val KEY_DEVICE_ID = "device_id"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun masterKeyB64(context: Context): String? = prefs(context).getString(KEY_MASTER, null)

    fun saveMasterKey(context: Context, base64: String) {
        prefs(context).edit().putString(KEY_MASTER, base64.trim()).apply()
    }

    fun masterKeyBytes(context: Context): ByteArray? {
        val base64 = masterKeyB64(context) ?: return null
        val bytes = CryptoEngine.fromBase64(base64) ?: return null
        return if (bytes.size == 32) bytes else null
    }

    fun deviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "nx721j-" + UUID.randomUUID().toString().take(8)
        p.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun deviceName(): String = "NX721J"
}

class NXLinkDaemonService : Service() {

    companion object {
        private const val TAG = "NXLinkService"
        private const val CHANNEL_ID = "nxlink_daemon"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.nxlink.app.action.STOP"
        const val ACTION_SEND_CLIP = "com.nxlink.app.action.SEND_CLIP"
        const val EXTRA_CLIP_TEXT = "clip_text"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, NXLinkDaemonService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NXLinkDaemonService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var notificationManager: NotificationManager
    private lateinit var client: BleProximityClient
    private lateinit var clipboard: ClipboardProvider
    private var started = false

    private val listener = object : BleProximityClient.Listener {
        override fun onStateChanged(state: BleProximityClient.LinkState) {
            DaemonState.state.value = state
            notify(state.label)
        }

        override fun onRssiChanged(smoothedRssi: Int) {
            DaemonState.rssi.value = smoothedRssi
        }

        override fun onClipReceived(text: String) {
            clipboard.applyRemoteText(text)
            recordClip("Mac", text)
            notify(DaemonState.state.value.label)
        }

        override fun onPeerVerified(peerName: String, peerDeviceId: String) {
            DaemonState.peerName.value = "$peerName · ${peerDeviceId.take(8)}…"
        }

        override fun onLog(message: String) {
            Log.i(TAG, message)
            DaemonState.log(message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannel()
        startAsForeground("正在初始化…")

        val masterKey = NXLinkPrefs.masterKeyBytes(this)
        if (masterKey == null) {
            DaemonState.log("未配置 MasterKey，服务拒绝启动")
            stopSelf()
            return
        }

        clipboard = ForegroundClipboardProvider(this)
        android.util.Log.i("NXLinkShizuku", "running=" + ShizukuBridge.isRunning() + " authorized=" + ShizukuBridge.isAuthorized() + " backend=" + clipboard.backendLabel)
        if (ShizukuBridge.isRunning() && !ShizukuBridge.isAuthorized()) {
            ShizukuBridge.requestPermission()
        }
        DaemonState.backend.value = clipboard.backendLabel

        client = BleProximityClient(
            context = this,
            masterKey = masterKey,
            deviceId = NXLinkPrefs.deviceId(this),
            deviceName = NXLinkPrefs.deviceName(),
            listener = listener
        )

        clipboard.start { text ->
            recordClip("手机", text)
            notify(DaemonState.state.value.label)
            scope.launch { client.sendText(text) }
        }
        client.start()

        started = true
        isRunning = true
        DaemonState.log("前台服务已启动，等待 MAC 广播")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SEND_CLIP) {
            val direct = intent.getStringExtra(EXTRA_CLIP_TEXT)
            if (!direct.isNullOrEmpty()) sendClipText(direct) else sendCurrentClipboard()
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (started) {
            client.stop()
            clipboard.stop()
        }
        isRunning = false
        DaemonState.state.value = BleProximityClient.LinkState.IDLE
        DaemonState.backend.value = "未启动"
        DaemonState.log("前台服务已停止")
        notificationManager.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun sendClipText(text: String) {
        if (text.isEmpty()) return
        if (::client.isInitialized) {
            recordClip("手机", text)
            scope.launch { client.sendText(text) }
            notify(DaemonState.state.value.label)
        }
    }

    private fun sendCurrentClipboard() {
        val manager = getSystemService(android.content.ClipboardManager::class.java)
        val clip = manager?.primaryClip
        if (clip == null || clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        if (text.isEmpty()) return
        if (::client.isInitialized) {
            recordClip("手机", text)
            scope.launch { client.sendText(text) }
            notify(DaemonState.state.value.label)
        }
    }


    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NXLink 近场同步",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持与 Mac 的 BLE 近场剪贴板通道"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun startAsForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(stateText: String): Notification {
        val lines = DaemonState.recent.value
        val body = if (lines.isEmpty()) {
            "还没有同步过内容"
        } else {
            lines.joinToString("\n") { "${it.direction} · ${it.time}\n${it.preview}" }
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("NXLink · $stateText")
            .setContentText(body.substringBefore("\n"))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun recordClip(direction: String, text: String) {
        val entry = RecentClip(
            direction = direction,
            preview = previewOf(text),
            time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        )
        DaemonState.recent.value = (listOf(entry) + DaemonState.recent.value).take(3)
        DaemonState.lastPreview.value = entry.preview
        DaemonState.lastDirection.value = direction
        DaemonState.lastSync.value = entry.time
    }

    private fun previewOf(text: String): String {
        var flat = text.replace("\r", " ").replace("\n", " ")
        flat = flat.replace(Regex("```+"), " ")
        flat = flat.replace(Regex("[`*_#>~]+"), "")
        flat = flat.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= 26) flat else flat.take(26) + "…"
    }

    private fun notify(text: String) {
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }
}
