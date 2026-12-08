package com.nxlink.app.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.RemoteViews
import com.nxlink.app.R
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.clipboard.ClipboardProvider
import com.nxlink.app.clipboard.ShizukuBridge
import com.nxlink.app.clipboard.SmartClipboardProvider
import com.nxlink.app.protocol.*
import com.nxlink.app.transfer.ActiveChannel
import com.nxlink.app.transfer.AirDropManager
import com.nxlink.app.transfer.TransferProgress
import com.nxlink.app.ui.MainActivity
import com.nxlink.app.ui.PushClipboardActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class RecentClip(
    val sourceTag: String,
    val preview: String,
    val fullText: String?,
    val time: String,
    val isFile: Boolean = false,
    val thumbnailUri: Uri? = null
)

data class ReceivedFileEntry(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val savedUri: Uri?,
    val time: String,
    val thumbnailUri: Uri? = null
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
    val sentFiles = MutableStateFlow<List<ReceivedFileEntry>>(emptyList())
    val logs = MutableStateFlow<List<String>>(emptyList())
    val backend = MutableStateFlow("未启动")
    val backgroundCapable = MutableStateFlow(false)
    val outboundTransfer = MutableStateFlow<TransferProgress?>(null)
    val inboundTransfer = MutableStateFlow<TransferProgress?>(null)
    val sessionFingerprint = MutableStateFlow<String?>(null)
    val activeChannel = MutableStateFlow(ActiveChannel.NONE)
    val channelHint = MutableStateFlow<String?>(null)
    val apIsolationSuspected = MutableStateFlow(false)
    fun log(line: String) { logs.update { (it + line).takeLast(80) } }
}

object NXLinkPrefs {
    private const val FILE = "nxlink_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_PAUSE_SCREEN_OFF = "pause_screen_off"
    private const val KEY_SKIP_SENSITIVE = "skip_sensitive"
    private const val KEY_SYNC_MAC_CLIP_IMAGES = "sync_mac_clip_images"
    private const val KEY_NOTIFICATION_SYNC = "notification_sync_enabled"
    private const val KEY_ALLOWED_NOTIF_PACKAGES = "allowed_notif_packages"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun masterKeyB64(context: Context): String? = SecureKeyStore.loadMasterKeyBase64(prefs(context))
    fun saveMasterKey(context: Context, base64: String) = SecureKeyStore.saveMasterKeyBase64(prefs(context), base64)
    fun clearMasterKey(context: Context) = SecureKeyStore.clearMasterKey(prefs(context))
    fun masterKeyBytes(context: Context): ByteArray? = masterKeyB64(context)?.let { CryptoEngine.fromBase64(it) }?.takeIf { it.size == 32 }
    fun pairFingerprint(context: Context): CryptoEngine.SecurityFingerprint? = masterKeyBytes(context)?.let { CryptoEngine.pairFingerprint(it) }
    fun pauseWhenScreenOff(context: Context): Boolean = prefs(context).getBoolean(KEY_PAUSE_SCREEN_OFF, true)
    fun setPauseWhenScreenOff(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_PAUSE_SCREEN_OFF, value).apply() }
    fun skipSensitive(context: Context): Boolean = prefs(context).getBoolean(KEY_SKIP_SENSITIVE, true)
    fun setSkipSensitive(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_SKIP_SENSITIVE, value).apply() }
    fun syncMacClipImages(context: Context): Boolean = prefs(context).getBoolean(KEY_SYNC_MAC_CLIP_IMAGES, true)
    fun setSyncMacClipImages(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_SYNC_MAC_CLIP_IMAGES, value).apply() }
    fun notificationSyncEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_NOTIFICATION_SYNC, false)
    fun setNotificationSyncEnabled(context: Context, value: Boolean) { prefs(context).edit().putBoolean(KEY_NOTIFICATION_SYNC, value).apply() }
    fun allowedNotificationPackages(context: Context): Set<String> = prefs(context).getStringSet(KEY_ALLOWED_NOTIF_PACKAGES, emptySet())?.toSet() ?: emptySet()
    fun setAllowedNotificationPackages(context: Context, packages: Set<String>) { prefs(context).edit().putStringSet(KEY_ALLOWED_NOTIF_PACKAGES, packages).apply() }

    fun deviceId(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        return ("android-" + UUID.randomUUID().toString().take(8)).also { p.edit().putString(KEY_DEVICE_ID, it).apply() }
    }

    fun deviceName(context: Context): String {
        val props = listOf("ro.product.marketname", "ro.vendor.oplus.market.name", "ro.vivo.market.name", "ro.config.marketing_name", "ro.product.odm.marketname")
        for (prop in props) {
            val v = readProp(prop)
            if (!v.isNullOrBlank() && !v.equals(Build.MODEL, ignoreCase = true)) return formatName(v)
        }
        val sysName = runCatching { android.provider.Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()?.trim()
        if (!sysName.isNullOrBlank() && !sysName.equals(Build.MODEL, ignoreCase = true)) return formatName(sysName)
        val model = Build.MODEL?.trim().orEmpty()
        KNOWN_MODELS[model.uppercase(Locale.ROOT)]?.let { return it }
        if (model.isNotEmpty()) {
            val brand = Build.BRAND?.trim().orEmpty()
            return if (brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true)) "${formatName(brand)} $model" else model
        }
        return "Android"
    }

    private fun readProp(key: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun formatName(raw: String): String =
        raw.trim().let { if (it.startsWith("nubia ")) "Nubia " + it.removePrefix("nubia ") else it }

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
        private const val AIRDROP_NOTIFY_ID = 2001
        const val ACTION_STOP = "com.nxlink.app.action.STOP"
        const val ACTION_RELOAD_CONFIG = "com.nxlink.app.action.RELOAD_CONFIG"
        const val ACTION_SEND_CLIP = "com.nxlink.app.action.SEND_CLIP"
        const val ACTION_COPY_LATEST = "com.nxlink.app.action.COPY_LATEST"
        const val ACTION_SEND_URIS = "com.nxlink.app.action.SEND_URIS"
        const val ACTION_CANCEL_TRANSFER = "com.nxlink.app.action.CANCEL_TRANSFER"
        const val ACTION_CLEAR_AIRDROP_NOTIFS = "com.nxlink.app.action.CLEAR_AIRDROP_NOTIFS"
        const val ACTION_RECONNECT_PROBE = "com.nxlink.app.action.RECONNECT_PROBE"
        const val EXTRA_CLIP_TEXT = "clip_text"
        const val EXTRA_URIS = "uris"
        const val EXTRA_TRANSFER_ID = "transfer_id"

        @Volatile var isRunning = false
            private set
        @Volatile private var runningInstance: NXLinkDaemonService? = null

        fun start(context: Context) { context.startForegroundService(Intent(context, NXLinkDaemonService::class.java)) }
        fun stop(context: Context) { context.stopService(Intent(context, NXLinkDaemonService::class.java)) }
        fun reloadConfig(context: Context) {
            context.startForegroundService(Intent(context, NXLinkDaemonService::class.java).apply { action = ACTION_RELOAD_CONFIG })
        }
        fun sendText(context: Context, text: String) {
            val svc = runningInstance
            if (svc != null) {
                svc.dispatchLocalText(text)
                return
            }
            runCatching {
                context.startService(Intent(context, NXLinkDaemonService::class.java).apply { action = ACTION_SEND_CLIP; putExtra(EXTRA_CLIP_TEXT, text) })
            }
        }
        fun sendCurrentClipboardNow(context: Context) {
            context.startForegroundService(Intent(context, NXLinkDaemonService::class.java).apply { action = ACTION_SEND_CLIP })
        }
        fun syncForegroundClipboard() {
            runningInstance?.syncForegroundClipboardInternal()
        }
        fun sendUris(context: Context, uris: List<Uri>) {
            context.startForegroundService(Intent(context, NXLinkDaemonService::class.java).apply {
                action = ACTION_SEND_URIS
                putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        }
        fun cancelTransfer(context: Context, transferId: String) {
            if (transferId.isEmpty()) return
            val svc = runningInstance
            if (svc != null) {
                svc.cancelTransferInternal(transferId)
                return
            }
            runCatching {
                context.startService(Intent(context, NXLinkDaemonService::class.java).apply {
                    action = ACTION_CANCEL_TRANSFER
                    putExtra(EXTRA_TRANSFER_ID, transferId)
                })
            }
        }
        fun sendNotificationSync(context: Context, msg: NotificationSyncMessage, force: Boolean = false): Boolean {
            if (!force && !NXLinkPrefs.notificationSyncEnabled(context)) return false
            val svc = runningInstance ?: return false
            return svc.dispatchNotificationSync(msg)
        }
        fun reconnectAndReprobe(context: Context) {
            val svc = runningInstance
            if (svc != null) {
                svc.reconnectAndReprobeInternal()
                return
            }
            if (NXLinkPrefs.masterKeyBytes(context) != null) {
                start(context)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var notificationManager: NotificationManager
    private lateinit var client: BleProximityClient
    private lateinit var clipboard: ClipboardProvider
    private lateinit var airDrop: AirDropManager
    private var started = false
    private var lastLocalCopyAtMs = 0L
    private val pendingAirDropNotifs = mutableListOf<Triple<String, String, Boolean>>()

    private val listener = object : BleProximityClient.Listener {
        override fun onStateChanged(state: BleProximityClient.LinkState) {
            DaemonState.state.value = state
            if (state != BleProximityClient.LinkState.ACTIVE) {
                if (::airDrop.isInitialized) airDrop.resetChannelTruth()
                DaemonState.activeChannel.value = ActiveChannel.NONE
                DaemonState.channelHint.value = null
                DaemonState.apIsolationSuspected.value = false
            }
            notifyDaemon(state.label)
        }
        override fun onRssiChanged(smoothedRssi: Int) { DaemonState.rssi.value = smoothedRssi }
        override fun onPeerVerified(peerName: String, peerDeviceId: String) {
            DaemonState.peerName.value = peerName
            if (::airDrop.isInitialized) airDrop.reprobeNetworkChannel(resetPeerTruth = true)
        }
        override fun onSessionFingerprintChanged(fingerprint: String?) {
            DaemonState.sessionFingerprint.value = fingerprint
        }
        override fun onPingPong(message: PingPongMessage) {
            if (::airDrop.isInitialized) airDrop.onPeerPingPong(message)
        }
        override fun onTransferOffer(offer: TransferOfferMessage) { airDrop.onTransferOffer(offer) }
        override fun onTransferDecision(decision: TransferDecisionMessage) { airDrop.onTransferDecision(decision) }
        override fun onTransferUpgrade(upgrade: TransferUpgradeMessage) { airDrop.onTransferUpgrade(upgrade) }
        override fun onTransferCancel(cancel: TransferCancelMessage) { airDrop.onTransferCancel(cancel) }
        override fun onStreamChunk(slice: StreamChunkSlice) { airDrop.onStreamChunk(slice) }
        override fun onStreamAck(ack: StreamAckMessage) { airDrop.onStreamAck(ack) }
        override fun onLog(message: String) { Log.i(TAG, message); DaemonState.log(message) }
        override fun onClipReceived(text: String, timestampMs: Long) {
            if (timestampMs > 0L && lastLocalCopyAtMs > 0L && timestampMs + 1500L < lastLocalCopyAtMs) return
            clipboard.applyRemoteText(text)
            recordClip("Mac", text, isFile = false, thumbnailUri = null)
            notifyDaemon(DaemonState.state.value.label)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Laink 近场同步", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notificationManager.createNotificationChannel(NotificationChannel(AIRDROP_CHANNEL_ID, "Laink 隔空投送", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(NOTIFICATION_ID, buildDaemonNotification("正在初始化…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        val masterKey = NXLinkPrefs.masterKeyBytes(this) ?: run { stopSelf(); return }
        clipboard = SmartClipboardProvider(this, { NXLinkPrefs.pauseWhenScreenOff(this) }, { NXLinkPrefs.skipSensitive(this) })
        if (ShizukuBridge.isRunning() && !ShizukuBridge.isAuthorized()) ShizukuBridge.requestPermission()

        airDrop = AirDropManager(
            context = this,
            clientProvider = { if (::client.isInitialized) client else null },
            syncMacClipImagesProvider = { NXLinkPrefs.syncMacClipImages(this) },
            onOutboundProgress = { p -> emitTransfer(DaemonState.outboundTransfer, p) },
            onInboundProgress = { p -> emitTransfer(DaemonState.inboundTransfer, p) },
            onFileReceived = { fileName, mimeType, sizeBytes, savedUri, isClipImage ->
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val thumb = if (mimeType.startsWith("image/") || mimeType.startsWith("video/")) savedUri else null
                DaemonState.receivedFiles.update { (listOf(ReceivedFileEntry(fileName, mimeType, sizeBytes, savedUri, time, thumb)) + it).take(30) }
                recordClip("Mac", if (isClipImage) "图片 · $fileName" else "文件 · $fileName", isFile = true, thumbnailUri = thumb)
                notifyDaemon(DaemonState.state.value.label)
                notifyAirDropReceived(fileName, mimeType, savedUri, isClipImage)
            },
            onFileSent = { fileName, mimeType, sizeBytes, openUri, thumbUri ->
                val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                DaemonState.sentFiles.update { (listOf(ReceivedFileEntry(fileName, mimeType, sizeBytes, openUri, time, thumbUri)) + it).take(30) }
                recordClip("手机", "隔空投送 · $fileName", isFile = true, thumbnailUri = thumbUri)
                notifyDaemon(DaemonState.state.value.label)
            },
            onChannelChanged = { channel, hint, apIsolated ->
                DaemonState.activeChannel.value = channel
                DaemonState.channelHint.value = hint
                DaemonState.apIsolationSuspected.value = apIsolated
            }
        )
        airDrop.startNetworkMonitor()

        client = BleProximityClient(
            context = this,
            masterKey = masterKey,
            deviceId = NXLinkPrefs.deviceId(this),
            deviceName = NXLinkPrefs.deviceName(this),
            listener = listener,
            localIpsProvider = {
                val snap = airDrop.collectLocalIpSnapshot()
                snap.lanIps to snap.vpnIps
            },
            localTcpPortProvider = { airDrop.localProbeTcpPort() }
        )
        clipboard.start(
            onLocalText = { text ->
                lastLocalCopyAtMs = System.currentTimeMillis()
                recordClip("手机", text, isFile = false, thumbnailUri = null)
                notifyDaemon(DaemonState.state.value.label)
                scope.launch { client.sendText(text) }
            },
            onBackendChanged = { label, bg ->
                DaemonState.backend.value = label
                DaemonState.backgroundCapable.value = bg
            }
        )
        client.start()
        started = true; isRunning = true
        runningInstance = this
    }

    internal fun dispatchLocalText(text: String) {
        if (text.isEmpty() || !::client.isInitialized) return
        lastLocalCopyAtMs = System.currentTimeMillis()
        recordClip("手机", text, isFile = false, thumbnailUri = null)
        scope.launch { client.sendText(text) }
        notifyDaemon(DaemonState.state.value.label)
    }

    internal fun cancelTransferInternal(transferId: String) {
        if (::airDrop.isInitialized) airDrop.cancelTransfer(transferId)
    }

    internal fun syncForegroundClipboardInternal() {
        if (::clipboard.isInitialized) clipboard.syncForegroundNow()
    }

    internal fun dispatchNotificationSync(msg: NotificationSyncMessage): Boolean {
        if (!::client.isInitialized) return false
        val ok = client.sendNotificationSync(msg)
        if (ok) {
            Log.i(TAG, "已发送通知同步 id=${msg.id} app=${msg.appName} isOtp=${msg.isOtp}")
            DaemonState.log("通知同步 → Mac：${msg.appName}${msg.otpCode?.let { " ($it)" } ?: ""}")
        }
        return ok
    }

    internal fun reconnectAndReprobeInternal() {
        if (::airDrop.isInitialized) airDrop.reprobeNetworkChannel()
        if (::client.isInitialized) client.reconnectNow()
    }

    private fun emitTransfer(flow: MutableStateFlow<TransferProgress?>, p: TransferProgress?) {
        flow.value = p
        if (p?.completed == true || p?.error != null) {
            scope.launch { delay(3500); if (flow.value?.transferId == p.transferId) flow.value = null }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SEND_CLIP -> {
                val direct = intent.getStringExtra(EXTRA_CLIP_TEXT)
                val text = if (!direct.isNullOrEmpty()) direct else if (::clipboard.isInitialized) clipboard.readCurrentText() else null
                if (!text.isNullOrEmpty() && ::client.isInitialized) {
                    lastLocalCopyAtMs = System.currentTimeMillis()
                    recordClip("手机", text, isFile = false, thumbnailUri = null)
                    scope.launch { client.sendText(text) }
                    notifyDaemon(DaemonState.state.value.label)
                }
            }
            ACTION_COPY_LATEST -> {
                val latest = DaemonState.recent.value.firstOrNull { !it.isFile && !it.fullText.isNullOrEmpty() }?.fullText
                if (!latest.isNullOrEmpty() && ::clipboard.isInitialized) clipboard.applyRemoteText(latest)
            }
            ACTION_SEND_URIS -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(EXTRA_URIS)
                }
                if (!uris.isNullOrEmpty() && ::airDrop.isInitialized) airDrop.sendUris(uris)
            }
            ACTION_CANCEL_TRANSFER -> {
                val tid = intent.getStringExtra(EXTRA_TRANSFER_ID)
                if (!tid.isNullOrEmpty() && ::airDrop.isInitialized) airDrop.cancelTransfer(tid)
            }
            ACTION_CLEAR_AIRDROP_NOTIFS -> {
                synchronized(pendingAirDropNotifs) { pendingAirDropNotifs.clear() }
            }
            ACTION_RECONNECT_PROBE -> {
                reconnectAndReprobeInternal()
            }
            ACTION_RELOAD_CONFIG -> {
                val masterKey = NXLinkPrefs.masterKeyBytes(this)
                if (masterKey == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (started && ::client.isInitialized) client.stop()
                client = BleProximityClient(
                    context = this,
                    masterKey = masterKey,
                    deviceId = NXLinkPrefs.deviceId(this),
                    deviceName = NXLinkPrefs.deviceName(this),
                    listener = listener,
                    localIpsProvider = {
                        val snap = airDrop.collectLocalIpSnapshot()
                        snap.lanIps to snap.vpnIps
                    },
                    localTcpPortProvider = { airDrop.localProbeTcpPort() }
                )
                client.start()
                started = true
                isRunning = true
            }
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (runningInstance === this) runningInstance = null
        if (::airDrop.isInitialized) airDrop.shutdown()
        if (started) { client.stop(); clipboard.stop() }
        isRunning = false
        DaemonState.state.value = BleProximityClient.LinkState.IDLE
        DaemonState.backend.value = "未启动"
        DaemonState.backgroundCapable.value = false
        DaemonState.peerName.value = null
        DaemonState.sessionFingerprint.value = null
        DaemonState.activeChannel.value = ActiveChannel.NONE
        DaemonState.channelHint.value = null
        DaemonState.apIsolationSuspected.value = false
        DaemonState.outboundTransfer.value = null
        DaemonState.inboundTransfer.value = null
        notificationManager.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildDaemonNotification(stateText: String): Notification {
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val lines = DaemonState.recent.value
        val latest = lines.firstOrNull()
        val title = "Laink · $stateText"
        val body = if (latest == null) "${if (DaemonState.backgroundCapable.value) "后台全局" else "前台模式"} · 剪切板与文件投送就绪"
        else "${latest.sourceTag}${latest.time}> ${latest.preview}"
        val copyIntent = PendingIntent.getService(this, 1, Intent(this, NXLinkDaemonService::class.java).apply { action = ACTION_COPY_LATEST }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pushIntent = PendingIntent.getActivity(this, 2, Intent(this, PushClipboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val views = RemoteViews(packageName, R.layout.notification_daemon).apply {
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_body, body)
            setOnClickPendingIntent(R.id.btn_copy, copyIntent)
            setOnClickPendingIntent(R.id.btn_sync, pushIntent)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(views)
            .setCustomBigContentView(views)
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun notifyAirDropReceived(fileName: String, mimeType: String, savedUri: Uri?, isClipImage: Boolean) {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val snapshot = synchronized(pendingAirDropNotifs) {
            pendingAirDropNotifs.add(0, Triple(time, fileName, isClipImage))
            if (pendingAirDropNotifs.size > 20) pendingAirDropNotifs.removeAt(pendingAirDropNotifs.lastIndex)
            pendingAirDropNotifs.toList()
        }
        val pi = savedUri?.let {
            PendingIntent.getActivity(this, AIRDROP_NOTIFY_ID, Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(it, mimeType); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val deletePi = PendingIntent.getService(
            this,
            AIRDROP_NOTIFY_ID + 1,
            Intent(this, NXLinkDaemonService::class.java).apply { action = ACTION_CLEAR_AIRDROP_NOTIFS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val count = snapshot.size
        val builder = Notification.Builder(this, AIRDROP_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setDeleteIntent(deletePi)
            .setOnlyAlertOnce(count > 1)
            .apply { if (pi != null) setContentIntent(pi) }

        if (count == 1) {
            val sub = if (mimeType.startsWith("image/") || mimeType.startsWith("video/")) "$fileName · 已存入相册 DCIM/Laink" else "$fileName · 已存入下载/Laink"
            builder.setContentTitle(if (isClipImage) "已收到 Mac 剪切板图片" else "隔空投送已接收")
                .setContentText(sub)
        } else {
            val inbox = Notification.InboxStyle().setSummaryText("共 $count 项")
            snapshot.take(6).forEach { (t, name, _) -> inbox.addLine("Mac$t> $name") }
            builder.setContentTitle("已收到 $count 项文件")
                .setContentText("Mac$time> $fileName")
                .setNumber(count)
                .setStyle(inbox)
        }
        runCatching { notificationManager.notify(AIRDROP_NOTIFY_ID, builder.build()) }
    }

    private fun recordClip(sourceTag: String, text: String, isFile: Boolean, thumbnailUri: Uri?) {
        val flat = text.replace("\r", " ").replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        val entry = RecentClip(sourceTag, if (flat.length <= 36) flat else flat.take(36) + "…", if (isFile) null else text, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()), isFile, thumbnailUri)
        DaemonState.recent.update { (listOf(entry) + it).take(30) }
        DaemonState.lastPreview.value = entry.preview
        DaemonState.lastDirection.value = sourceTag
        DaemonState.lastSync.value = entry.time
    }

    private fun notifyDaemon(text: String) { runCatching { notificationManager.notify(NOTIFICATION_ID, buildDaemonNotification(text)) } }
}
