package com.nxlink.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.nxlink.app.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

class BleProximityClient(
    private val context: Context,
    private val masterKey: ByteArray,
    private val deviceId: String,
    private val deviceName: String,
    private val listener: Listener,
    private val localIpsProvider: () -> Pair<List<String>, List<String>> = { emptyList<String>() to emptyList() },
    private val localTcpPortProvider: () -> Int? = { null }
) {
    interface Listener {
        fun onStateChanged(state: LinkState)
        fun onRssiChanged(smoothedRssi: Int)
        fun onClipReceived(text: String, timestampMs: Long)
        fun onPeerVerified(peerName: String, peerDeviceId: String)
        fun onSessionFingerprintChanged(fingerprint: String?) {}
        fun onPingPong(message: PingPongMessage) {}
        fun onTransferOffer(offer: TransferOfferMessage) {}
        fun onTransferDecision(decision: TransferDecisionMessage) {}
        fun onTransferUpgrade(upgrade: TransferUpgradeMessage) {}
        fun onTransferCancel(cancel: TransferCancelMessage) {}
        fun onStreamChunk(slice: StreamChunkSlice) {}
        fun onStreamAck(ack: StreamAckMessage) {}
        fun onNotificationSync(notification: NotificationSyncMessage) {}
        fun onLog(message: String)
    }

    enum class LinkState(val label: String, val hint: String) {
        IDLE("未开启", "点下方按钮开启近场同步"),
        SCANNING("正在寻找附近的 Mac…", "将手机靠近 Mac，自动建立加密直连"),
        CONNECTING("正在建立连接…", "即将就绪"),
        HANDSHAKING("正在验证设备身份…", "端到端密钥协商中"),
        ACTIVE("已连接", "剪切板 · 文件投送已就绪"),
        STANDBY("已进入近场待机", "靠近 Mac 后自动恢复连接"),
        ERROR("蓝牙未就绪", "请确认手机与 Mac 蓝牙均已开启")
    }

    private companion object {
        const val TAG = "NXLinkBLE"
        const val SCAN_FALLBACK_MS = 18_000L
        const val GATT_TIMEOUT_MS = 10_000L
        const val L2CAP_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val RECONNECT_BASE_MS = 1_500L
        const val RECONNECT_MAX_MS = 20_000L
        const val RSSI_ACTIVE_DBM = -65
        const val RSSI_STANDBY_DBM = -75
        const val STANDBY_HOLD_MS = 15_000L
    }

    enum class StreamSendResult { SENT, PURGED, CLOSED }

    private data class OutboundBleFrame(val type: FrameType, val transferId: String?, val plaintext: ByteArray)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val purgedTransfers = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var state = LinkState.IDLE
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var sessionKey: ByteArray? = null
    @Volatile var peerBtClassicAddr: String? = null
        private set
    @Volatile var peerRfcommChannel: Int = 0
        private set
    @Volatile var peerLanIps: List<String> = emptyList()
        private set
    @Volatile var peerVpnIps: List<String> = emptyList()
        private set
    @Volatile var peerTcpPort: Int = 0
        private set
    @Volatile private var localReportedChannel: String? = null
    @Volatile private var localApIsolated: Boolean? = null
    private val rfcommActiveCount = AtomicInteger(0)
    @Volatile private var smoothedRssi: Float? = null
    @Volatile private var lastInboundAt = 0L
    @Volatile private var pendingNonce: ByteArray? = null
    @Volatile private var pendingEph: CryptoEngine.EphemeralX25519? = null
    @Volatile private var stagedText: String? = null
    @Volatile private var running = false
    @Volatile private var scanActive = false
    @Volatile private var sawScanResult = false
    @Volatile private var farSinceMs = 0L
    @Volatile private var nextConnectAtMs = 0L
    @Volatile private var connectAttempt = 0
    @Volatile private var controlOutbound: Channel<OutboundBleFrame>? = null
    @Volatile private var chunkOutbound: Channel<OutboundBleFrame>? = null

    private var scanner: BluetoothLeScanner? = null
    private var gattHolder: BluetoothGatt? = null
    private var sessionJob: Job? = null
    private var writerJob: Job? = null
    private var heartbeatJob: Job? = null
    private var handshakeTimeoutJob: Job? = null
    private var scanFallbackJob: Job? = null
    private var useServiceFilter = true
    private var receiverRegistered = false

    val currentState: LinkState get() = state
    fun activeSessionKey(): ByteArray? = sessionKey?.copyOf()
    fun activeMasterKey(): ByteArray = masterKey.copyOf()

    fun beginRfcommTransfer() {
        rfcommActiveCount.incrementAndGet()
    }

    fun endRfcommTransfer() {
        rfcommActiveCount.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun updateLocalChannelTruth(reportedChannel: String?, apIsolated: Boolean?) {
        localReportedChannel = reportedChannel
        localApIsolated = apIsolated
    }

    fun sendChannelPing(
        reportedChannel: String,
        apIsolated: Boolean,
        lanIps: List<String>? = null,
        vpnIps: List<String>? = null
    ): Boolean {
        localReportedChannel = reportedChannel
        localApIsolated = apIsolated
        if (state != LinkState.ACTIVE) return false
        return enqueueControl(
            FrameType.PING_PONG,
            PingPongMessage(true, System.currentTimeMillis(), reportedChannel, apIsolated, lanIps, vpnIps).toJsonBytes()
        )
    }

    @SuppressLint("MissingPermission")
    fun requestHighSpeedLink(highSpeed: Boolean) {
        val g = gattHolder ?: return
        runCatching {
            g.requestConnectionPriority(if (highSpeed) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            if (highSpeed) g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
        }
    }

    fun start() {
        if (running) return
        running = true
        registerAdapterReceiver()
        if (bluetoothManager?.adapter?.isEnabled != true) { setState(LinkState.ERROR); return }
        beginScan(lowPower = false)
    }

    fun stop() {
        running = false
        unregisterAdapterReceiver()
        stopScanInternal()
        closeSocketQuietly()
        listOf(heartbeatJob, handshakeTimeoutJob, writerJob, sessionJob).forEach { it?.cancel() }
        heartbeatJob = null; handshakeTimeoutJob = null; writerJob = null; sessionJob = null
        closeOutboundChannels()
        sessionKey = null; stagedText = null
        peerLanIps = emptyList(); peerVpnIps = emptyList(); peerTcpPort = 0
        localReportedChannel = null; localApIsolated = null
        listener.onSessionFingerprintChanged(null)
        setState(LinkState.IDLE)
    }

    fun reconnectNow() {
        if (!running) {
            start()
            return
        }
        connectAttempt = 0
        nextConnectAtMs = 0L
        useServiceFilter = true
        sawScanResult = false
        closeSession("手动重连探测", LinkState.SCANNING)
        beginScan(lowPower = false)
    }

    fun sendText(text: String) {
        if (state != LinkState.ACTIVE) { stagedText = text; return }
        val msg = runCatching { ClipInlineMessage.create(text) }.getOrNull() ?: return
        if (!enqueueControl(FrameType.CLIP_INLINE, msg.toJsonBytes())) stagedText = text
    }

    fun sendTransferOffer(offer: TransferOfferMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.TRANSFER_OFFER, offer.toJsonBytes())
    fun sendTransferDecision(decision: TransferDecisionMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.TRANSFER_DECISION, decision.toJsonBytes())
    fun sendTransferUpgrade(upgrade: TransferUpgradeMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.TRANSFER_UPGRADE, upgrade.toJsonBytes())
    fun sendTransferCancel(cancel: TransferCancelMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.TRANSFER_CANCEL, cancel.toJsonBytes())
    fun sendStreamAck(ack: StreamAckMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.STREAM_ACK, ack.toJsonBytes())
    fun sendNotificationSync(msg: NotificationSyncMessage) = state == LinkState.ACTIVE && enqueueControl(FrameType.NOTIFICATION_SYNC, msg.toJsonBytes())

    suspend fun sendStreamChunk(transferId: String, fileIndex: Int, chunkIndex: Int, bytes: ByteArray): StreamSendResult {
        if (state != LinkState.ACTIVE) return StreamSendResult.CLOSED
        if (purgedTransfers.remove(transferId)) return StreamSendResult.PURGED
        val ch = chunkOutbound ?: return StreamSendResult.CLOSED
        val payload = StreamChunkCodec.encode(transferId, fileIndex, chunkIndex, bytes)
        return try {
            ch.send(OutboundBleFrame(FrameType.STREAM_CHUNK, transferId, payload))
            if (purgedTransfers.remove(transferId)) StreamSendResult.PURGED else StreamSendResult.SENT
        } catch (_: Exception) {
            StreamSendResult.CLOSED
        }
    }

    fun purgeStreamChunks(transferId: String) {
        purgedTransfers.add(transferId)
        val ch = chunkOutbound ?: return
        while (true) {
            val next = ch.tryReceive().getOrNull() ?: break
            if (next.transferId != transferId) {
                ch.trySend(next)
                break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginScan(lowPower: Boolean) {
        if (!running) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) { setState(LinkState.ERROR); return }
        stopScanInternal()
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()
        val filters = if (useServiceFilter) listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(NXLinkProtocol.SERVICE_UUID)).build()) else emptyList()
        scanner = adapter.bluetoothLeScanner
        try {
            scanner?.startScan(filters, settings, scanCallback)
            scanActive = true
            setState(if (lowPower) LinkState.STANDBY else LinkState.SCANNING)
        } catch (e: SecurityException) {
            setState(LinkState.ERROR); log("缺少蓝牙扫描权限：${e.message}"); return
        }
        if (useServiceFilter && !sawScanResult) {
            scanFallbackJob?.cancel()
            scanFallbackJob = scope.launch {
                delay(SCAN_FALLBACK_MS)
                if (running && !sawScanResult && scanActive) {
                    useServiceFilter = false
                    beginScan(lowPower = state == LinkState.STANDBY)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        scanActive = false
        scanFallbackJob?.cancel(); scanFallbackJob = null
        scanner?.let { runCatching { it.stopScan(scanCallback) } }
        scanner = null
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!useServiceFilter && result.scanRecord?.serviceUuids?.any { it.uuid == NXLinkProtocol.SERVICE_UUID } != true) return
            handleScanResult(result)
        }
        override fun onScanFailed(errorCode: Int) { setState(LinkState.ERROR); log("扫描失败 code=$errorCode") }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        if (!running) return
        sawScanResult = true
        val prev = smoothedRssi
        val smooth = if (prev == null) result.rssi.toFloat() else prev + 0.3f * (result.rssi - prev)
        smoothedRssi = smooth
        listener.onRssiChanged(smooth.toInt())
        val now = SystemClock.elapsedRealtime()
        when (state) {
            LinkState.SCANNING, LinkState.STANDBY -> if (smooth >= RSSI_ACTIVE_DBM && now >= nextConnectAtMs) startSession(result.device)
            LinkState.ACTIVE -> if (smooth < RSSI_STANDBY_DBM) {
                if (farSinceMs == 0L) farSinceMs = now
                else if (now - farSinceMs >= STANDBY_HOLD_MS) closeSession("远场待机", LinkState.STANDBY)
            } else farSinceMs = 0L
            else -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSession(device: BluetoothDevice) {
        if (sessionJob?.isActive == true) return
        stopScanInternal()
        closeSocketQuietly()
        setState(LinkState.CONNECTING)
        sessionJob = scope.launch {
            try {
                runSession(device)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                log("会话中断：${e.message}")
                connectAttempt += 1
                nextConnectAtMs = SystemClock.elapsedRealtime() + min(RECONNECT_MAX_MS, RECONNECT_BASE_MS shl min(connectAttempt - 1, 3))
                setState(LinkState.STANDBY)
            } finally {
                handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
                heartbeatJob?.cancel(); heartbeatJob = null
                writerJob?.cancel(); writerJob = null
                closeOutboundChannels()
                closeSocketQuietly()
                sessionKey = null; pendingNonce = null; pendingEph = null
                peerLanIps = emptyList(); peerVpnIps = emptyList(); peerTcpPort = 0
                localReportedChannel = null; localApIsolated = null
                listener.onSessionFingerprintChanged(null)
                if (running && state != LinkState.IDLE) {
                    if (state != LinkState.ERROR && state != LinkState.STANDBY) setState(LinkState.STANDBY)
                    if (!scanActive) beginScan(lowPower = false)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSession(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        val (psm, gatt) = try {
            readPsmViaGatt(device)
        } catch (e: IOException) {
            if (isTransientGattError(e.message)) {
                delay(450)
                readPsmViaGatt(device)
            } else {
                throw e
            }
        }
        gattHolder = gatt
        delay(200)
        val channel = device.createInsecureL2capChannel(psm)
        socket = channel
        withTimeout(L2CAP_TIMEOUT_MS) { channel.connect() }
        startOutboundWriter(channel)
        setState(LinkState.HANDSHAKING)
        lastInboundAt = SystemClock.elapsedRealtime()
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = scope.launch {
            delay(HANDSHAKE_TIMEOUT_MS)
            if (state == LinkState.HANDSHAKING) closeSocketQuietly()
        }

        val nonce = CryptoEngine.randomBytes(NXLinkProtocol.HANDSHAKE_NONCE_BYTES)
        val eph = runCatching { CryptoEngine.generateEphemeralX25519() }.getOrNull()
        pendingNonce = nonce; pendingEph = eph
        val (lanIps, vpnIps) = runCatching { localIpsProvider() }.getOrDefault(emptyList<String>() to emptyList())
        val localTcpPort = runCatching { localTcpPortProvider() }.getOrNull()?.takeIf { it > 0 }
        enqueueControl(
            FrameType.HELLO_AUTH,
            HelloAuthMessage(
                step = 1,
                role = "android",
                deviceId = deviceId,
                deviceName = deviceName,
                nonceB64 = CryptoEngine.base64(nonce),
                authHmacB64 = null,
                ephemeralPubB64 = eph?.let { CryptoEngine.base64(it.publicKeyRaw32) },
                deviceModel = Build.MODEL,
                lanIps = lanIps.takeIf { it.isNotEmpty() },
                vpnIps = vpnIps.takeIf { it.isNotEmpty() },
                tcpPort = localTcpPort
            ).toJsonBytes()
        )
        connectAttempt = 0
        startHeartbeat()

        val input = channel.inputStream
        val decoder = FrameDecoder()
        val buf = ByteArray(65_536)
        while (true) {
            val r = input.read(buf)
            if (r < 0) break
            if (r == 0) continue
            lastInboundAt = SystemClock.elapsedRealtime()
            for (frame in decoder.append(buf, 0, r)) handleFrame(frame)
        }
    }

    private fun isTransientGattError(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        return listOf("133", "status=8", "status=19", "status=22", "status=62", "status=257", "读取 PSM", "未找到 PSM").any { message.contains(it) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readPsmViaGatt(device: BluetoothDevice): Pair<Int, BluetoothGatt> = withTimeout(GATT_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            var gatt: BluetoothGatt? = null
            val cb = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        runCatching {
                            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                            g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                        }
                        g.discoverServices()
                    } else {
                        runCatching { g.close() }
                        if (cont.isActive) cont.resumeWithException(IOException("GATT 失败 status=$status"))
                    }
                }
                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    val ch = g.getService(NXLinkProtocol.SERVICE_UUID)?.getCharacteristic(NXLinkProtocol.PSM_UUID)
                    if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
                        runCatching { g.disconnect(); g.close() }
                        if (cont.isActive) cont.resumeWithException(IOException("未找到 PSM status=$status"))
                        return
                    }
                    g.readCharacteristic(ch)
                }
                override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                    handlePsmRead(g, value, status)
                }

                @Suppress("DEPRECATION")
                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        handlePsmRead(g, c.value ?: ByteArray(0), status)
                    }
                }

                private fun handlePsmRead(g: BluetoothGatt, value: ByteArray, status: Int) {
                    if (!cont.isActive) { runCatching { g.disconnect(); g.close() }; return }
                    if (status == BluetoothGatt.GATT_SUCCESS && value.size == 2) {
                        cont.resume((((value[0].toInt() and 0xFF) shl 8) or (value[1].toInt() and 0xFF)) to g)
                    } else {
                        runCatching { g.disconnect(); g.close() }
                        cont.resumeWithException(IOException("读取 PSM 失败 status=$status"))
                    }
                }
            }
            gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) { cont.resumeWithException(IOException("connectGatt 返回 null")); return@suspendCancellableCoroutine }
            cont.invokeOnCancellation { runCatching { gatt?.disconnect(); gatt?.close() } }
        }
    }

    private suspend fun handleFrame(frame: NXFrame) {
        if (frame.type == FrameType.HELLO_AUTH) { handleHello(frame.payload); return }
        val key = sessionKey ?: throw NXProtocolException("握手未完成")
        val plain = CryptoEngine.open(frame.payload, key)
        when (frame.type) {
            FrameType.CLIP_INLINE -> ClipInlineMessage.parse(plain).takeIf { it.verifyIntegrity() }?.let { listener.onClipReceived(it.text, it.timestampMs) }
            FrameType.TRANSFER_OFFER -> listener.onTransferOffer(TransferOfferMessage.parse(plain))
            FrameType.TRANSFER_DECISION -> listener.onTransferDecision(TransferDecisionMessage.parse(plain))
            FrameType.TRANSFER_UPGRADE -> listener.onTransferUpgrade(TransferUpgradeMessage.parse(plain))
            FrameType.TRANSFER_CANCEL -> listener.onTransferCancel(TransferCancelMessage.parse(plain))
            FrameType.STREAM_CHUNK -> listener.onStreamChunk(StreamChunkCodec.decode(plain))
            FrameType.STREAM_ACK -> listener.onStreamAck(StreamAckMessage.parse(plain))
            FrameType.NOTIFICATION_SYNC -> listener.onNotificationSync(NotificationSyncMessage.parse(plain))
            FrameType.PING_PONG -> {
                val pp = PingPongMessage.parse(plain)
                if (pp.lanIps != null) peerLanIps = pp.lanIps
                if (pp.vpnIps != null) peerVpnIps = pp.vpnIps
                listener.onPingPong(pp)
                if (pp.ping) {
                    enqueueControl(
                        FrameType.PING_PONG,
                        PingPongMessage(false, System.currentTimeMillis(), localReportedChannel, localApIsolated).toJsonBytes()
                    )
                }
            }
            else -> Unit
        }
    }

    private suspend fun handleHello(payload: ByteArray) {
        val h = HelloAuthMessage.parse(payload)
        if (h.step != 2) return
        val mNonce = h.nonceB64?.let { CryptoEngine.fromBase64(it) } ?: throw NXProtocolException("step2 nonce 非法")
        val aNonce = pendingNonce ?: throw NXProtocolException("本机 nonce 丢失")
        val eph = pendingEph; pendingEph = null
        val peerPub = h.ephemeralPubB64?.let { CryptoEngine.fromBase64(it) }
        val key = if (eph != null && peerPub != null && peerPub.size == NXLinkProtocol.X25519_KEY_BYTES) {
            CryptoEngine.deriveSessionKeyPfs(masterKey, CryptoEngine.x25519SharedSecret(eph.privateKey, peerPub), mNonce, aNonce)
        } else {
            CryptoEngine.deriveSessionKey(masterKey, mNonce, aNonce)
        }
        val received = h.authHmacB64 ?: throw NXProtocolException("step2 缺少 authHmacB64")
        if (!CryptoEngine.verifyAuthHmac(CryptoEngine.authHmacBase64(key, deviceId), received)) throw NXProtocolException("配对码校验失败")
        sessionKey = key
        peerBtClassicAddr = h.btClassicAddr
        peerRfcommChannel = h.rfcommChannel ?: 0
        peerLanIps = h.lanIps.orEmpty()
        peerVpnIps = h.vpnIps.orEmpty()
        peerTcpPort = h.tcpPort ?: 0
        val localTcpPort = runCatching { localTcpPortProvider() }.getOrNull()?.takeIf { it > 0 }
        enqueueControl(
            FrameType.HELLO_AUTH,
            HelloAuthMessage(
                step = 3,
                role = "android",
                deviceId = deviceId,
                deviceName = deviceName,
                nonceB64 = CryptoEngine.base64(aNonce),
                authHmacB64 = CryptoEngine.authHmacBase64(key, h.deviceId),
                deviceModel = Build.MODEL,
                tcpPort = localTcpPort
            ).toJsonBytes()
        )
        handshakeTimeoutJob?.cancel(); handshakeTimeoutJob = null
        setState(LinkState.ACTIVE)
        listener.onSessionFingerprintChanged(CryptoEngine.sessionFingerprint(key))
        listener.onPeerVerified(h.deviceName.ifEmpty { h.deviceId }, h.deviceId)
        val pending = stagedText; stagedText = null
        if (!pending.isNullOrEmpty()) sendText(pending)
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(NXLinkProtocol.HEARTBEAT_INTERVAL_MS)
                if (rfcommActiveCount.get() > 0) {
                    lastInboundAt = SystemClock.elapsedRealtime()
                    continue
                }
                if (SystemClock.elapsedRealtime() - lastInboundAt > NXLinkProtocol.HEARTBEAT_TIMEOUT_MS) { closeSocketQuietly(); break }
                enqueueControl(
                    FrameType.PING_PONG,
                    PingPongMessage(true, System.currentTimeMillis(), localReportedChannel, localApIsolated).toJsonBytes()
                )
            }
        }
    }

    private fun startOutboundWriter(channel: BluetoothSocket) {
        closeOutboundChannels()
        val ctrl = Channel<OutboundBleFrame>(Channel.UNLIMITED)
        val chunks = Channel<OutboundBleFrame>(2)
        controlOutbound = ctrl
        chunkOutbound = chunks
        purgedTransfers.clear()
        writerJob?.cancel()
        writerJob = scope.launch(Dispatchers.IO) {
            val output = runCatching { channel.outputStream }.getOrNull() ?: return@launch
            while (isActive) {
                val frame = ctrl.tryReceive().getOrNull() ?: runCatching {
                    select<OutboundBleFrame> {
                        ctrl.onReceive { it }
                        chunks.onReceive { it }
                    }
                }.getOrNull() ?: break
                if (frame.type == FrameType.STREAM_CHUNK && frame.transferId != null && purgedTransfers.contains(frame.transferId)) {
                    continue
                }
                val bytes = runCatching {
                    if (frame.type.isEncrypted) CryptoEngine.sealFrame(frame.type, frame.plaintext, sessionKey ?: return@launch)
                    else FrameCodec.encode(frame.type, frame.plaintext)
                }.getOrNull() ?: continue
                try {
                    output.write(bytes)
                    output.flush()
                } catch (_: IOException) {
                    closeSocketQuietly()
                    break
                }
            }
        }
    }

    private fun enqueueControl(type: FrameType, plaintext: ByteArray): Boolean {
        val ch = controlOutbound ?: return false
        return ch.trySend(OutboundBleFrame(type, null, plaintext)).isSuccess
    }

    private fun closeOutboundChannels() {
        controlOutbound?.close(); controlOutbound = null
        chunkOutbound?.close(); chunkOutbound = null
        purgedTransfers.clear()
    }

    private fun closeSession(reason: String, next: LinkState) {
        log("关闭会话：$reason")
        listOf(handshakeTimeoutJob, heartbeatJob, writerJob, sessionJob).forEach { it?.cancel() }
        handshakeTimeoutJob = null; heartbeatJob = null; writerJob = null; sessionJob = null
        closeOutboundChannels()
        closeSocketQuietly()
        sessionKey = null; pendingNonce = null; pendingEph = null; smoothedRssi = null; farSinceMs = 0L
        peerLanIps = emptyList(); peerVpnIps = emptyList(); peerTcpPort = 0
        localReportedChannel = null; localApIsolated = null
        listener.onSessionFingerprintChanged(null)
        setState(next)
        if (next == LinkState.STANDBY && running) { useServiceFilter = true; beginScan(lowPower = true) }
    }

    private fun closeSocketQuietly() {
        socket?.let { runCatching { it.close() } }; socket = null
        gattHolder?.let { runCatching { it.disconnect(); it.close() } }; gattHolder = null
    }

    private fun setState(next: LinkState) { if (state != next) { state = next; listener.onStateChanged(next) } }
    private fun log(msg: String) { Log.i(TAG, msg); listener.onLog(msg) }

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> if (running) beginScan(lowPower = false)
                BluetoothAdapter.STATE_OFF -> { closeSocketQuietly(); heartbeatJob?.cancel(); setState(LinkState.ERROR) }
            }
        }
    }

    private fun registerAdapterReceiver() {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(adapterReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(adapterReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private fun unregisterAdapterReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(adapterReceiver) }; receiverRegistered = false
    }
}
