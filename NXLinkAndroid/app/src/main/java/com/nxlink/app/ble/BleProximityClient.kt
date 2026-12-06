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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.nxlink.app.protocol.ClipInlineMessage
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.FrameCodec
import com.nxlink.app.protocol.FrameDecoder
import com.nxlink.app.protocol.FrameType
import com.nxlink.app.protocol.HelloAuthMessage
import com.nxlink.app.protocol.NXFrame
import com.nxlink.app.protocol.NXLinkProtocol
import com.nxlink.app.protocol.NXProtocolException
import com.nxlink.app.protocol.PingPongMessage
import com.nxlink.app.protocol.StreamAckMessage
import com.nxlink.app.protocol.StreamChunkCodec
import com.nxlink.app.protocol.StreamChunkSlice
import com.nxlink.app.protocol.TransferDecisionMessage
import com.nxlink.app.protocol.TransferOfferMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

class BleProximityClient(
    private val context: Context,
    private val masterKey: ByteArray,
    private val deviceId: String,
    private val deviceName: String,
    private val listener: Listener
) {

    interface Listener {
        fun onStateChanged(state: LinkState)
        fun onRssiChanged(smoothedRssi: Int)
        fun onClipReceived(text: String, timestampMs: Long)
        fun onPeerVerified(peerName: String, peerDeviceId: String)
        fun onTransferOffer(offer: TransferOfferMessage) {}
        fun onTransferDecision(decision: TransferDecisionMessage) {}
        fun onStreamChunk(slice: StreamChunkSlice) {}
        fun onStreamAck(ack: StreamAckMessage) {}
        fun onLog(message: String)
    }

    enum class LinkState(val label: String, val hint: String) {
        IDLE("未开启", "点下方按钮开启近场同步"),
        SCANNING("正在寻找附近的 Mac…", "将手机靠近 Mac，自动建立加密直连"),
        CONNECTING("正在建立连接…", "即将就绪"),
        HANDSHAKING("正在验证设备身份…", "端到端密钥协商中"),
        ACTIVE("已连接", "剪贴板与隔空投送已就绪"),
        STANDBY("已进入近场待机", "靠近 Mac 后自动恢复连接"),
        ERROR("蓝牙未就绪", "请确认手机与 Mac 蓝牙均已开启")
    }

    private companion object {
        const val TAG = "NXLinkBLE"
        const val SCAN_FALLBACK_MS = 18_000L
        const val GATT_TIMEOUT_MS = 10_000L
        const val L2CAP_CONNECT_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val RECONNECT_BASE_MS = 1_500L
        const val RECONNECT_MAX_MS = 20_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bluetoothManager: BluetoothManager? =
        context.getSystemService(BluetoothManager::class.java)

    private val writeMutex = Mutex()

    @Volatile private var state: LinkState = LinkState.IDLE
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var sessionKey: ByteArray? = null
    @Volatile private var smoothedRssi: Float? = null
    @Volatile private var lastInboundAt: Long = 0L
    @Volatile private var pendingAndroidNonce: ByteArray? = null
    @Volatile private var pendingEphemeralX25519: CryptoEngine.EphemeralX25519? = null
    @Volatile private var stagedText: String? = null
    @Volatile private var running = false
    @Volatile private var scanActive = false
    @Volatile private var sawScanResult = false
    @Volatile private var farSinceMs = 0L
    @Volatile private var nextConnectAtMs = 0L
    @Volatile private var connectAttempt = 0

    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var gattHolder: BluetoothGatt? = null
    private var sessionJob: Job? = null
    private var heartbeatJob: Job? = null
    private var handshakeTimeoutJob: Job? = null
    private var scanFallbackJob: Job? = null
    private var useServiceFilter = true
    private var receiverRegistered = false

    val currentState: LinkState get() = state

    fun activeSessionKey(): ByteArray? = sessionKey?.copyOf()

    @SuppressLint("MissingPermission")
    fun requestHighSpeedLink(highSpeed: Boolean) {
        val gatt = gattHolder ?: return
        runCatching {
            gatt.requestConnectionPriority(
                if (highSpeed) BluetoothGatt.CONNECTION_PRIORITY_HIGH
                else BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            )
            if (highSpeed) {
                gatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                )
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        registerAdapterReceiver()
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("蓝牙未开启，等待用户打开")
            setState(LinkState.ERROR)
            return
        }
        beginScan(lowPower = false)
    }

    fun stop() {
        running = false
        unregisterAdapterReceiver()
        stopScanInternal()
        closeSocketQuietly()
        heartbeatJob?.cancel()
        heartbeatJob = null
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = null
        sessionJob?.cancel()
        sessionJob = null
        sessionKey = null
        stagedText = null
        setState(LinkState.IDLE)
        log("近场客户端已停止")
    }

    fun sendText(text: String) {
        if (state != LinkState.ACTIVE) {
            stagedText = text
            log("连接恢复中，已暂存最新文本待自动补发")
            return
        }
        scope.launch {
            val message = try {
                ClipInlineMessage.create(text)
            } catch (error: Exception) {
                log("文本超过内联上限：${error.message}")
                return@launch
            }
            if (writeFrame(FrameType.CLIP_INLINE, message.toJsonBytes())) {
                log("已发送剪贴板文本 ${message.text.toByteArray(Charsets.UTF_8).size} 字节")
            } else {
                stagedText = text
            }
        }
    }

    suspend fun sendTransferOffer(offer: TransferOfferMessage): Boolean {
        if (state != LinkState.ACTIVE) return false
        return writeFrame(FrameType.TRANSFER_OFFER, offer.toJsonBytes())
    }

    suspend fun sendTransferDecision(decision: TransferDecisionMessage): Boolean {
        if (state != LinkState.ACTIVE) return false
        return writeFrame(FrameType.TRANSFER_DECISION, decision.toJsonBytes())
    }

    suspend fun sendStreamChunk(transferId: String, fileIndex: Int, chunkIndex: Int, bytes: ByteArray): Boolean {
        if (state != LinkState.ACTIVE) return false
        val encoded = StreamChunkCodec.encode(transferId, fileIndex, chunkIndex, bytes)
        return writeFrame(FrameType.STREAM_CHUNK, encoded)
    }

    suspend fun sendStreamAck(ack: StreamAckMessage): Boolean {
        if (state != LinkState.ACTIVE) return false
        return writeFrame(FrameType.STREAM_ACK, ack.toJsonBytes())
    }

    @SuppressLint("MissingPermission")
    private fun beginScan(lowPower: Boolean) {
        if (!running) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) {
            setState(LinkState.ERROR)
            return
        }

        stopScanInternal()

        val settings = ScanSettings.Builder()
            .setScanMode(
                if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER
                else ScanSettings.SCAN_MODE_LOW_LATENCY
            )
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val filters = if (useServiceFilter) {
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(NXLinkProtocol.SERVICE_UUID)).build())
        } else {
            emptyList()
        }

        scanner = adapter.bluetoothLeScanner
        try {
            scanner?.startScan(filters, settings, scanCallback)
            scanActive = true
            setState(if (lowPower) LinkState.STANDBY else LinkState.SCANNING)
            log("开始扫描（${if (lowPower) "低功耗" else "快速发现"}${if (useServiceFilter) "" else "·兼容模式"}）")
        } catch (error: SecurityException) {
            setState(LinkState.ERROR)
            log("缺少蓝牙扫描权限：${error.message}")
            return
        }

        if (useServiceFilter && !sawScanResult) {
            scanFallbackJob?.cancel()
            scanFallbackJob = scope.launch {
                delay(SCAN_FALLBACK_MS)
                if (running && !sawScanResult && scanActive) {
                    log("18s 未发现目标，切换兼容扫描")
                    useServiceFilter = false
                    beginScan(lowPower = state == LinkState.STANDBY)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        scanActive = false
        scanFallbackJob?.cancel()
        scanFallbackJob = null
        val activeScanner = scanner
        scanner = null
        if (activeScanner != null) {
            runCatching { activeScanner.stopScan(scanCallback) }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!useServiceFilter) {
                val uuids = result.scanRecord?.serviceUuids
                val matches = uuids?.any { it.uuid == NXLinkProtocol.SERVICE_UUID } == true
                if (!matches) return
            }
            handleScanResult(result)
        }

        override fun onScanFailed(errorCode: Int) {
            log("扫描失败 code=$errorCode")
            setState(LinkState.ERROR)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        if (!running) return
        sawScanResult = true

        val rssi = result.rssi
        val previous = smoothedRssi
        val smooth = if (previous == null) {
            rssi.toFloat()
        } else {
            previous + NXLinkProtocol.RSSI_SMOOTHING_ALPHA * (rssi - previous)
        }
        smoothedRssi = smooth
        listener.onRssiChanged(smooth.toInt())

        val now = SystemClock.elapsedRealtime()
        when (state) {
            LinkState.SCANNING, LinkState.STANDBY -> {
                if (smooth >= NXLinkProtocol.RSSI_ACTIVE_DBM && now >= nextConnectAtMs) {
                    startSession(result.device)
                }
            }

            LinkState.ACTIVE -> {
                if (smooth < NXLinkProtocol.RSSI_STANDBY_DBM) {
                    if (farSinceMs == 0L) {
                        farSinceMs = now
                    } else if (now - farSinceMs >= NXLinkProtocol.STANDBY_HOLD_MS) {
                        log("信号持续减弱，进入近场待机")
                        closeSession("远场待机", LinkState.STANDBY)
                    }
                } else {
                    farSinceMs = 0L
                }
            }

            else -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun startSession(device: BluetoothDevice) {
        if (sessionJob?.isActive == true) return

        stopScanInternal()
        setState(LinkState.CONNECTING)
        log("发现 Mac，建立加密通道：${device.address}")

        sessionJob = scope.launch {
            try {
                runSession(device)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("会话中断：${error.message}")
                connectAttempt += 1
                val backoff = min(
                    RECONNECT_MAX_MS,
                    RECONNECT_BASE_MS shl min(connectAttempt - 1, 3)
                )
                nextConnectAtMs = SystemClock.elapsedRealtime() + backoff
                log("${backoff}ms 后自动重连（第 $connectAttempt 次）")
                setState(LinkState.STANDBY)
            } finally {
                handshakeTimeoutJob?.cancel()
                handshakeTimeoutJob = null
                closeSocketQuietly()
                sessionKey = null
                pendingAndroidNonce = null
                heartbeatJob?.cancel()
                heartbeatJob = null
                if (running && state != LinkState.IDLE) {
                    if (state != LinkState.ERROR && state != LinkState.STANDBY) {
                        setState(LinkState.STANDBY)
                    }
                    if (!scanActive) {
                        beginScan(lowPower = false)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSession(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        val (psm, gatt) = try {
            readPsmViaGatt(device)
        } catch (firstErr: IOException) {
            if (firstErr.message?.contains("133") == true) {
                log("遇到 GATT 133，400ms 后快速重试")
                delay(400)
                readPsmViaGatt(device)
            } else {
                throw firstErr
            }
        }
        gattHolder = gatt
        log("读取到通道 PSM=$psm")

        delay(200)

        val channel = device.createInsecureL2capChannel(psm)
        socket = channel
        withTimeout(L2CAP_CONNECT_TIMEOUT_MS) {
            channel.connect()
        }
        log("L2CAP 已接通，开始双向认证")

        setState(LinkState.HANDSHAKING)
        lastInboundAt = SystemClock.elapsedRealtime()
        startHandshakeTimeout()

        val androidNonce = CryptoEngine.randomBytes(NXLinkProtocol.HANDSHAKE_NONCE_BYTES)
        val ephemeral = runCatching { CryptoEngine.generateEphemeralX25519() }.getOrNull()
        pendingAndroidNonce = androidNonce
        pendingEphemeralX25519 = ephemeral
        val step1 = HelloAuthMessage(
            step = 1,
            role = "android",
            deviceId = deviceId,
            deviceName = deviceName,
            nonceB64 = CryptoEngine.base64(androidNonce),
            authHmacB64 = null,
            ephemeralPubB64 = ephemeral?.let { CryptoEngine.base64(it.publicKeyRaw32) }
        )
        writeFrame(FrameType.HELLO_AUTH, step1.toJsonBytes())

        connectAttempt = 0
        startHeartbeat()
        readLoop(channel)
        log("对端关闭 L2CAP 通道")
    }

    private fun startHandshakeTimeout() {
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = scope.launch {
            delay(HANDSHAKE_TIMEOUT_MS)
            if (state == LinkState.HANDSHAKING) {
                log("握手超时（10s），断开重试")
                closeSocketQuietly()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readPsmViaGatt(device: BluetoothDevice): Pair<Int, BluetoothGatt> =
        withTimeout(GATT_TIMEOUT_MS) {
            suspendCancellableCoroutine<Pair<Int, BluetoothGatt>> { continuation ->
                var gatt: BluetoothGatt? = null

                val callback = object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            runCatching {
                                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                                g.setPreferredPhy(
                                    BluetoothDevice.PHY_LE_2M_MASK,
                                    BluetoothDevice.PHY_LE_2M_MASK,
                                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                                )
                            }
                            g.discoverServices()
                        } else {
                            runCatching { g.close() }
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("GATT 连接失败 status=$status"))
                            }
                        }
                    }

                    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                        val characteristic = g
                            .getService(NXLinkProtocol.SERVICE_UUID)
                            ?.getCharacteristic(NXLinkProtocol.PSM_UUID)
                        if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                            runCatching { g.disconnect(); g.close() }
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("未找到 PSM 特征（status=$status）")
                                )
                            }
                            return
                        }
                        g.readCharacteristic(characteristic)
                    }

                    override fun onCharacteristicRead(
                        g: BluetoothGatt,
                        characteristic: BluetoothGattCharacteristic,
                        value: ByteArray,
                        status: Int
                    ) {
                        if (!continuation.isActive) {
                            runCatching { g.disconnect(); g.close() }
                            return
                        }
                        if (status == BluetoothGatt.GATT_SUCCESS && value.size == 2) {
                            val psm = ((value[0].toInt() and 0xFF) shl 8) or
                                (value[1].toInt() and 0xFF)
                            continuation.resume(psm to g)
                        } else {
                            runCatching { g.disconnect(); g.close() }
                            continuation.resumeWithException(
                                IOException("读取 PSM 失败 status=$status len=${value.size}")
                            )
                        }
                    }
                }

                gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) {
                    continuation.resumeWithException(IOException("connectGatt 返回 null"))
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation {
                    runCatching { gatt?.disconnect() }
                    runCatching { gatt?.close() }
                }
            }
        }

    private suspend fun readLoop(channel: BluetoothSocket) {
        val input = channel.inputStream
        val decoder = FrameDecoder()
        val buffer = ByteArray(65_536)

        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            lastInboundAt = SystemClock.elapsedRealtime()
            for (frame in decoder.append(buffer, 0, read)) {
                handleFrame(frame)
            }
        }
    }

    private suspend fun handleFrame(frame: NXFrame) {
        if (frame.type == FrameType.HELLO_AUTH) {
            handleHello(frame.payload)
            return
        }

        val key = sessionKey ?: throw NXProtocolException("握手未完成，收到 ${frame.type} 帧")
        val plaintext = CryptoEngine.open(frame.payload, key)

        when (frame.type) {
            FrameType.CLIP_INLINE -> {
                val message = ClipInlineMessage.parse(plaintext)
                if (!message.verifyIntegrity()) {
                    log("收到文本 SHA-256 不一致，丢弃")
                    return
                }
                listener.onClipReceived(message.text, message.timestampMs)
            }

            FrameType.TRANSFER_OFFER -> {
                val offer = TransferOfferMessage.parse(plaintext)
                listener.onTransferOffer(offer)
            }

            FrameType.TRANSFER_DECISION -> {
                val decision = TransferDecisionMessage.parse(plaintext)
                listener.onTransferDecision(decision)
            }

            FrameType.STREAM_CHUNK -> {
                val slice = StreamChunkCodec.decode(plaintext)
                listener.onStreamChunk(slice)
            }

            FrameType.STREAM_ACK -> {
                val ack = StreamAckMessage.parse(plaintext)
                listener.onStreamAck(ack)
            }

            FrameType.PING_PONG -> {
                val ping = PingPongMessage.parse(plaintext)
                if (ping.ping) {
                    writeFrame(
                        FrameType.PING_PONG,
                        PingPongMessage(false, System.currentTimeMillis()).toJsonBytes()
                    )
                }
            }

            else -> Unit
        }
    }

    private suspend fun handleHello(payload: ByteArray) {
        val hello = HelloAuthMessage.parse(payload)
        when (hello.step) {
            2 -> {
                val macNonceB64 = hello.nonceB64
                    ?: throw NXProtocolException("step2 缺少 nonceB64")
                val macNonce = CryptoEngine.fromBase64(macNonceB64)
                    ?: throw NXProtocolException("step2 nonceB64 非法")
                val androidNonce = pendingAndroidNonce
                    ?: throw NXProtocolException("本机 nonce 丢失")

                val localEph = pendingEphemeralX25519
                val peerEphPub = hello.ephemeralPubB64?.let { CryptoEngine.fromBase64(it) }
                val key = if (localEph != null && peerEphPub != null && peerEphPub.size == NXLinkProtocol.X25519_KEY_BYTES) {
                    val shared = CryptoEngine.x25519SharedSecret(localEph.privateKey, peerEphPub)
                    CryptoEngine.deriveSessionKeyPfs(masterKey, shared, macNonce, androidNonce)
                } else {
                    CryptoEngine.deriveSessionKey(masterKey, macNonce, androidNonce)
                }
                pendingEphemeralX25519 = null

                val expected = CryptoEngine.authHmacBase64(key, deviceId)
                val received = hello.authHmacB64
                    ?: throw NXProtocolException("step2 缺少 authHmacB64")
                if (!CryptoEngine.verifyAuthHmac(expected, received)) {
                    throw NXProtocolException("Mac 身份校验失败，请检查配对码")
                }

                sessionKey = key
                val myHmac = CryptoEngine.authHmacBase64(key, hello.deviceId)
                val step3 = HelloAuthMessage(
                    step = 3,
                    role = "android",
                    deviceId = deviceId,
                    deviceName = deviceName,
                    nonceB64 = CryptoEngine.base64(androidNonce),
                    authHmacB64 = myHmac
                )
                writeFrame(FrameType.HELLO_AUTH, step3.toJsonBytes())

                handshakeTimeoutJob?.cancel()
                handshakeTimeoutJob = null
                setState(LinkState.ACTIVE)
                listener.onPeerVerified(hello.deviceName.ifEmpty { hello.deviceId }, hello.deviceId)
                log(if (localEph != null && peerEphPub != null) "X25519 前向保密握手通过，进入同步就绪态" else "双向验证通过，进入同步就绪态")

                val pending = stagedText
                stagedText = null
                if (!pending.isNullOrEmpty()) {
                    sendText(pending)
                }
            }

            else -> log("忽略 HELLO step=${hello.step}")
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(NXLinkProtocol.HEARTBEAT_INTERVAL_MS)
                val idle = SystemClock.elapsedRealtime() - lastInboundAt
                if (idle > NXLinkProtocol.HEARTBEAT_TIMEOUT_MS) {
                    log("心跳超时，断开重连")
                    closeSocketQuietly()
                    break
                }
                writeFrame(
                    FrameType.PING_PONG,
                    PingPongMessage(true, System.currentTimeMillis()).toJsonBytes()
                )
            }
        }
    }

    private suspend fun writeFrame(type: FrameType, plaintext: ByteArray): Boolean =
        writeMutex.withLock {
            val output = try {
                socket?.outputStream
            } catch (_: IOException) {
                null
            } ?: return@withLock false

            val bytes = try {
                if (type.isEncrypted) {
                    val key = sessionKey ?: return@withLock false
                    CryptoEngine.sealFrame(type, plaintext, key)
                } else {
                    FrameCodec.encode(type, plaintext)
                }
            } catch (error: Exception) {
                log("封包失败：${error.message}")
                return@withLock false
            }

            try {
                output.write(bytes)
                output.flush()
                true
            } catch (error: IOException) {
                log("写入失败：${error.message}")
                closeSocketQuietly()
                false
            }
        }

    private fun closeSession(reason: String, next: LinkState) {
        log("关闭会话：$reason")
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = null
        closeSocketQuietly()
        heartbeatJob?.cancel()
        heartbeatJob = null
        sessionJob?.cancel()
        sessionJob = null
        sessionKey = null
        pendingAndroidNonce = null
        smoothedRssi = null
        farSinceMs = 0L
        setState(next)

        if (next == LinkState.STANDBY && running) {
            useServiceFilter = true
            beginScan(lowPower = true)
        }
    }

    private fun closeSocketQuietly() {
        val current = socket
        socket = null
        if (current != null) {
            runCatching { current.close() }
        }
        releaseGatt()
    }

    private fun releaseGatt() {
        val gatt = gattHolder
        gattHolder = null
        if (gatt != null) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private fun setState(newState: LinkState) {
        if (state == newState) return
        state = newState
        listener.onStateChanged(newState)
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        listener.onLog(message)
    }

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> {
                    log("蓝牙已打开，恢复扫描")
                    if (running) beginScan(lowPower = false)
                }

                BluetoothAdapter.STATE_OFF -> {
                    log("蓝牙已关闭")
                    closeSocketQuietly()
                    heartbeatJob?.cancel()
                    setState(LinkState.ERROR)
                }
            }
        }
    }

    private fun registerAdapterReceiver() {
        if (receiverRegistered) return
        try {
            context.registerReceiver(
                adapterReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        } catch (error: Exception) {
            log("注册蓝牙状态广播失败：${error.message}")
        }
    }

    private fun unregisterAdapterReceiver() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(adapterReceiver) }
        receiverRegistered = false
    }
}
