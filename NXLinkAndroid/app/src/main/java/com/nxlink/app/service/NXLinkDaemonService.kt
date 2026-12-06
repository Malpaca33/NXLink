package com.nxlink.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.clipboard.ClipboardProvider
import com.nxlink.app.clipboard.ShizukuBridge
import com.nxlink.app.clipboard.SmartClipboardProvider
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.StreamAckMessage
import com.nxlink.app.protocol.StreamChunkSlice
import com.nxlink.app.protocol.TransferDecisionMessage
import com.nxlink.app.protocol.TransferOfferMessage
import com.nxlink.app.transfer.AirDropManager
import com.nxlink.app.transfer.TransferProgress
import com.nxlink.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class RecentClip(
    val sourceTag: String,
    val preview: String,
    val fullText: String?,
    val time: String,
    val isFile: Boolean = false
)

data class ReceivedFileEntry(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val savedUri: Uri?,
    val time: String
)

object DaemonState {
    val state = MutableStateFlow(BleProximityClient.LinkState.IDLE)
    val rssi = MutableStateFlow<Int?>(null)
    val peerName = MutableStateFlow<String?>(null)
    val lastSync = MutableStateFlow<String?>(null)
    val lastPreview = MutableStateFlow<String?>(null)
    val lastDirection = MutableStateFlow<String?>(null)
    val recent = MutableStateFlow<List<RecentClip>>(emptyList())
    val receivedFiles = MutableStateFlow<List<ReceivedFileEntry>>(emptyList())
    val logs = MutableStateFlow<List<String>>(emptyList())
    val backend = MutableStateFlow("未启动")
    val backgroundCapable = MutableStateFlow(false)
    val outboundTransfer = MutableStateFlow<TransferProgress?>(null)
    val inboundTransfer = MutableStateFlow<TransferProgress?>(null)

    fun log(line: String) {
        logs.value = (logs.value + line).takeLast(80)
    }
}

object NXLinkPrefs {

    private const val FILE = "nxlink_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_PAUSE_SCREEN_OFF = "pause_screen_off"
    private const val KEY_SKIP_SENSITIVE = "skip_sensitive"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun masterKeyB64(context: Context): String? =
        SecureKeyStore.loadMasterKeyBase64(prefs(context))

    fun saveMasterKey(context: Context, base64: String) {
        SecureKeyStore.saveMasterKeyBase64(prefs(context), base64)
    }

    fun clearMasterKey(context: Context) {
        SecureKeyStore.clearMasterKey(prefs(context))
    }

    fun masterKeyBytes(context: Context): ByteArray? {
        val base64 = masterKeyB64(context) ?: return null
        val bytes = CryptoEngine.fromBase64(base64) ?: return null
        return if (bytes.size == 32) bytes else null
    }

    fun pauseWhenScreenOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSE_SCREEN_OFF, true)

    fun setPauseWhenScreenOff(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSE_SCREEN_OFF, value).apply()
    }

    fun skipSensitive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SKIP_SENSITIVE, true)

    fun setSkipSensitive(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SKIP_SENSITIVE, value).apply()
    }

    fun deviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "android-" + UUID.randomUUID().toString().take(8)
        p.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun deviceName(context: Context): String {
        val propNames = listOf(
            "ro.product.marketname",
            "ro.vendor.oplus.market.name",
            "ro.vivo.market.name",
            "ro.config.marketing_name",
            "ro.product.odm.marketname"
        )
        for (prop in propNames) {
            val v = readSystemProperty(prop)
            if (!v.isNullOrBlank() && !v.equals(Build.MODEL, ignoreCase = true)) {
                return formatMarketingName(v)
            }
        }
        val sysName = runCatching {
            android.provider.Settings.Global.getString(context.contentResolver, "device_name")
        }.getOrNull()?.trim()
        if (!sysName.isNullOrBlank() && !sysName.equals(Build.MODEL, ignoreCase = true)) {
            return formatMarketingName(sysName)
        }
        val model = Build.MODEL?.trim().orEmpty()
        KNOWN_MODELS[model.uppercase(Locale.ROOT)]?.let { return it }
        if (model.isNotEmpty()) {
            val brand = Build.BRAND?.trim().orEmpty()
            return if (brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true)) {
                "${formatMarketingName(brand)} $model"
            } else {
                model
            }
        }
        return "Android"
    }

    private fun readSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, key, "") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun formatMarketingName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("nubia ", ignoreCase = false)) {
            return "Nubia " + trimmed.removePrefix("nubia ")
        }
        return trimmed
    }

    private val KNOWN_MODELS = mapOf(
        "NX721J" to "Nubia Z60 Ultra",
        "NX725J" to "Nubia Z60S Pro",
        "NX733J" to "Nubia Z70 Ultra",
        "NX729J" to "RedMagic 9 Pro",
        "NX769J" to "RedMagic 9S Pro",
        "NX789J" to "RedMagic 10 Pro"
    )
}

class NXLinkDaemonService : Service() {

    companion object {
        private const val TAG = "NXLinkService"
        private const val CHANNEL_ID = "nxlink_daemon"
        private const val AIRDROP_CHANNEL_ID = "nxlink_airdrop"
        private const val NOTIFICATION_ID = 1001
        private const val AIRDROP_NOTIFY_BASE = 2000
        const val ACTION_STOP = "com.nxlink.app.action.STOP"
        const val ACTION_SEND_CLIP = "com.nxlink.app.action.SEND_CLIP"
        const val ACTION_COPY_LATEST = "com.nxlink.app.action.COPY_LATEST"
        const val ACTION_SEND_URIS = "com.nxlink.app.action.SEND_URIS"
        const val EXTRA_CLIP_TEXT = "clip_text"
        const val EXTRA_URIS = "uris"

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

        fun sendText(context: Context, text: String) {
            val intent = Intent(context, NXLinkDaemonService::class.java).apply {
                action = ACTION_SEND_CLIP
                putExtra(EXTRA_CLIP_TEXT, text)
            }
            context.startForegroundService(intent)
        }

        fun sendCurrentClipboardNow(context: Context) {
            val intent = Intent(context, NXLinkDaemonService::class.java).apply {
                action = ACTION_SEND_CLIP
            }
            context.startForegroundService(intent)
        }

        fun sendUris(context: Context, uris: List<Uri>) {
            val intent = Intent(context, NXLinkDaemonService::class.java).apply {
                action = ACTION_SEND_URIS
                putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startForegroundService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var notificationManager: NotificationManager
    private lateinit var client: BleProximityClient
    private lateinit var clipboard: ClipboardProvider
    private lateinit var airDrop: AirDropManager
    private var started = false
    private var lastLocalCopyAtMs = 0L
    private var airdropNotifySeq = 1

    private val listener = object : BleProximityClient.Listener {
        override fun onStateChanged(state: BleProximityClient.LinkState) {
            DaemonState.state.value = state
            notifyDaemon(state.label)
        }

        override fun onRssiChanged(smoothedRssi: Int) {
            DaemonState.rssi.value = smoothedRssi
        }

        override fun onClipReceived(text: String, timestampMs: Long) {
            if (timestampMs > 0L && lastLocalCopyAtMs > 0L && timestampMs + 1500L < lastLocalCopyAtMs) {
                DaemonState.log("丢弃旧时间戳剪贴板帧，保留本机最新内容")
                return
            }
            clipboard.applyRemoteText(text)
            recordClip("Mac", text, isFile = false)
            notifyDaemon(DaemonState.state.value.label)
        }

        override fun onPeerVerified(peerName: String, peerDeviceId: String) {
            DaemonState.peerName.value = peerName
        }

        override fun onTransferOffer(offer: TransferOfferMessage) {
            airDrop.onTransferOffer(offer)
        }

        override fun onTransferDecision(decision: TransferDecisionMessage) {
            airDrop.onTransferDecision(decision)
        }

        override fun onStreamChunk(slice: StreamChunkSlice) {
            airDrop.onStreamChunk(slice)
        }

        override fun onStreamAck(ack: StreamAckMessage) {
            airDrop.onStreamAck(ack)
        }

        override fun onLog(message: String) {
            Log.i(TAG, message)
            DaemonState.log(message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannels()
        startAsForeground("正在初始化…")

        val masterKey = NXLinkPrefs.masterKeyBytes(this)
        if (masterKey == null) {
            DaemonState.log("未配置配对码，服务拒绝启动")
            stopSelf()
            return
        }

        clipboard = SmartClipboardProvider(
            context = this,
            pauseWhenScreenOff = { NXLinkPrefs.pauseWhenScreenOff(this) },
            skipSensitive = { NXLinkPrefs.skipSensitive(this) }
        )

        if (ShizukuBridge.isRunning() && !ShizukuBridge.isAuthorized()) {
            ShizukuBridge.requestPermission()
        }

        airDrop = AirDropManager(
            context = this,
            clientProvider = { if (::client.isInitialized) client else null },
            onOutboundProgress = { progress ->
                DaemonState.outboundTransfer.value = progress
                if (progress?.completed == true || progress?.error != null) {
                    scope.launch {
                        delay(3500)
                        if (DaemonState.outboundTransfer.value?.transferId == progress.transferId) {
                            DaemonState.outboundTransfer.value = null
                        }
                    }
                }
            },
            onInboundProgress = { progress ->
                DaemonState.inboundTransfer.value = progress
                if (progress?.completed == true || progress?.error != null) {
                    scope.launch {
                        delay(3500)
                        if (DaemonState.inboundTransfer.value?.transferId == progress.transferId) {
                            DaemonState.inboundTransfer.value = null
                        }
                    }
                }
            },
            onFileReceived = { fileName, mimeType, sizeBytes, savedUri, isClipImage ->
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val entry = ReceivedFileEntry(fileName, mimeType, sizeBytes, savedUri, time)
                DaemonState.receivedFiles.value = (listOf(entry) + DaemonState.receivedFiles.value).take(8)
                val label = if (isClipImage) "图片 · $fileName" else "文件 · $fileName"
                recordClip("Mac", label, isFile = true)
                notifyDaemon(DaemonState.state.value.label)
                notifyAirDropReceived(fileName, mimeType, savedUri, isClipImage)
            },
            onFileSent = { title, count ->
                val label = if (count > 1) "批量隔空投送 · $title" else "隔空投送 · $title"
                recordClip("手机", label, isFile = true)
                notifyDaemon(DaemonState.state.value.label)
            }
        )

        client = BleProximityClient(
            context = this,
            masterKey = masterKey,
            deviceId = NXLinkPrefs.deviceId(this),
            deviceName = NXLinkPrefs.deviceName(this),
            listener = listener
        )

        clipboard.start(
            onLocalText = { text ->
                lastLocalCopyAtMs = System.currentTimeMillis()
                recordClip("手机", text, isFile = false)
                notifyDaemon(DaemonState.state.value.label)
                scope.launch { client.sendText(text) }
            },
            onBackendChanged = { label, bgCapable ->
                DaemonState.backend.value = label
                DaemonState.backgroundCapable.value = bgCapable
                DaemonState.log("剪贴板引擎：$label")
            }
        )

        client.start()

        started = true
        isRunning = true
        DaemonState.log("同步服务已启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SEND_CLIP -> {
                val direct = intent.getStringExtra(EXTRA_CLIP_TEXT)
                if (!direct.isNullOrEmpty()) sendClipText(direct) else sendCurrentClipboard()
            }

            ACTION_COPY_LATEST -> {
                val latest = DaemonState.recent.value.firstOrNull { !it.isFile && !it.fullText.isNullOrEmpty() }?.fullText
                if (!latest.isNullOrEmpty() && ::clipboard.isInitialized) {
                    clipboard.applyRemoteText(latest)
                }
            }

            ACTION_SEND_URIS -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(EXTRA_URIS)
                }
                if (!uris.isNullOrEmpty() && ::airDrop.isInitialized) {
                    airDrop.sendUris(uris)
                }
            }

            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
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
        DaemonState.backgroundCapable.value = false
        DaemonState.peerName.value = null
        DaemonState.outboundTransfer.value = null
        DaemonState.inboundTransfer.value = null
        notificationManager.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun sendClipText(text: String) {
        if (text.isEmpty() || !::client.isInitialized) return
        lastLocalCopyAtMs = System.currentTimeMillis()
        recordClip("手机", text, isFile = false)
        scope.launch { client.sendText(text) }
        notifyDaemon(DaemonState.state.value.label)
    }

    private fun sendCurrentClipboard() {
        if (!::clipboard.isInitialized) return
        val text = clipboard.readCurrentText() ?: return
        sendClipText(text)
    }

    private fun createChannels() {
        val daemonChannel = NotificationChannel(
            CHANNEL_ID,
            "NXLink 近场同步",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持与 Mac 的近场剪贴板与隔空投送通道"
            setShowBadge(false)
        }
        val airDropChannel = NotificationChannel(
            AIRDROP_CHANNEL_ID,
            "NXLink 隔空投送",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "收到来自 Mac 的照片与文件提醒"
        }
        notificationManager.createNotificationChannel(daemonChannel)
        notificationManager.createNotificationChannel(airDropChannel)
    }

    private fun startAsForeground(text: String) {
        val notification = buildDaemonNotification(text)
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

    private fun buildDaemonNotification(stateText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val lines = DaemonState.recent.value
        val modeTag = if (DaemonState.backgroundCapable.value) "后台全局" else "前台模式"
        val body = if (lines.isEmpty()) {
            "$modeTag · 剪贴板与隔空投送就绪"
        } else {
            lines.take(3).joinToString("\n") { "${it.preview}【${it.sourceTag}·${it.time}】" }
        }
        val copyLatestIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NXLinkDaemonService::class.java).apply { action = ACTION_COPY_LATEST },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hasCopyable = lines.any { !it.isFile && !it.fullText.isNullOrEmpty() }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("NXLink · $stateText")
            .setContentText(body.substringBefore("\n"))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .apply {
                if (hasCopyable) {
                    addAction(
                        Notification.Action.Builder(
                            null,
                            "复制最新",
                            copyLatestIntent
                        ).build()
                    )
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun notifyAirDropReceived(fileName: String, mimeType: String, savedUri: Uri?, isClipImage: Boolean) {
        val contentIntent = if (savedUri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(savedUri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                this,
                airdropNotifySeq,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val title = if (isClipImage) "已收到 Mac 剪贴板图片" else "隔空投送已接收"
        val sub = if (mimeType.startsWith("image/") || mimeType.startsWith("video/")) {
            "$fileName · 已存入相册 DCIM/NXLink"
        } else {
            "$fileName · 已存入下载/NXLink"
        }
        val notif = Notification.Builder(this, AIRDROP_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(sub)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
        runCatching { notificationManager.notify(AIRDROP_NOTIFY_BASE + (airdropNotifySeq++ % 20), notif) }
    }

    private fun recordClip(sourceTag: String, text: String, isFile: Boolean) {
        val entry = RecentClip(
            sourceTag = sourceTag,
            preview = previewOf(text),
            fullText = if (isFile) null else text,
            time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()),
            isFile = isFile
        )
        DaemonState.recent.value = (listOf(entry) + DaemonState.recent.value).take(8)
        DaemonState.lastPreview.value = entry.preview
        DaemonState.lastDirection.value = sourceTag
        DaemonState.lastSync.value = entry.time
    }

    private fun previewOf(text: String): String {
        var flat = text.replace("\r", " ").replace("\n", " ")
        flat = flat.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= 36) flat else flat.take(36) + "…"
    }

    private fun notifyDaemon(text: String) {
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, buildDaemonNotification(text))
        }
    }
}
