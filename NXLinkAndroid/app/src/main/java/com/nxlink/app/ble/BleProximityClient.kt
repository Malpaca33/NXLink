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

/**
 * 近场 BLE 客户端：
 *   1. 硬件过滤扫描（ScanFilter = 7E400001），RSSI 指数移动平均；
 *   2. -65 / -75 dBm 滞回状态机（ACTIVE / STANDBY），远场连续 15s 才降级；
 *   3. 铁律：createInsecureL2capChannel 前必须先 stopScan，避免 WCN785x 射频抢占导致握手超时；
 *   4. L2CAP 就绪后跑三步 HELLO_AUTH，之后所有帧 ChaCha20-Poly1305 加密；
 *   5. 20s 心跳 / 60s 无入站超时断连；断连自动回 STANDBY 并按指数退避重连。
 */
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
        fun onClipReceived(text: String)
        fun onPeerVerified(peerName: String, peerDeviceId: String)
        fun onLog(message: String)
    }

    enum class LinkState(val label: String, val hint: String) {
        IDLE("还没开启", "点下面的按钮开始"),
        SCANNING("正在找你的电脑…", "把手机放到电脑旁边，等几秒"),
        CONNECTING("正在连接…", "马上就好"),
        HANDSHAKING("正在核对身份…", "第一次连接会慢一点"),
        ACTIVE("已连上，就在旁边", "两边复制的内容会自动同步"),
        STANDBY("手机离得有点远", "拿近一点，会自动重新连上"),
        ERROR("连接出了点问题", "看看蓝牙开没开，再试一次")
    }

    private companion object {
        const val TAG = "NXLinkBLE"
        const val SCAN_FALLBACK_MS = 25_000L
        const val GATT_TIMEOUT_MS = 12_000L
        const val RECONNECT_BASE_MS = 2_000L
        const val RECONNECT_MAX_MS = 30_000L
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
    private var scanFallbackJob: Job? = null
    private var useServiceFilter = true
    private var receiverRegistered = false

    val currentState: LinkState get() = state

    // MARK: - 生命周期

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
        sessionJob?.cancel()
        sessionJob = null
        sessionKey = null
        setState(LinkState.IDLE)
        log("近场客户端已停止")
    }

    fun sendText(text: String) {
        if (state != LinkState.ACTIVE) {
            log("尚未进入 ACTIVE，文本暂不外发")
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
            }
        }
    }

    // MARK: - 扫描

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
            log("开始扫描（${if (lowPower) "低占空比" else "高占空比"}${if (useServiceFilter) "" else "·无过滤回退"}）")
        } catch (error: SecurityException) {
            setState(LinkState.ERROR)
            log("缺少蓝牙扫描权限：${error.message}")
            return
        }

        // 25s 内一个包都没收到，且仍用服务过滤，则临时切换为无过滤扫描（仍校验 scanRecord）。
        if (useServiceFilter && !sawScanResult) {
            scanFallbackJob?.cancel()
            scanFallbackJob = scope.launch {
                delay(SCAN_FALLBACK_MS)
                if (running && !sawScanResult && scanActive) {
                    log("25s 未发现目标，切换无过滤扫描")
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
            try {
                activeScanner.stopScan(scanCallback)
            } catch (error: SecurityException) {
                log("停止扫描失败：${error.message}")
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            // 无过滤回退时必须自行校验广播里是否带目标服务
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
                // 已连接后重连的抖动保护：ACTIVE 掉线后必须重新满足 -65 才重连
                if (smooth >= NXLinkProtocol.RSSI_ACTIVE_DBM && now >= nextConnectAtMs) {
                    startSession(result.device)
                }
            }

            LinkState.ACTIVE -> {
                if (smooth < NXLinkProtocol.RSSI_STANDBY_DBM) {
                    if (farSinceMs == 0L) {
                        farSinceMs = now
                    } else if (now - farSinceMs >= NXLinkProtocol.STANDBY_HOLD_MS) {
                        log("RSSI 连续 15s < -75dBm，进入 STANDBY 省电")
                        closeSession("远场休眠", LinkState.STANDBY)
                    }
                } else {
                    farSinceMs = 0L
                }
            }

            else -> Unit
        }
    }

    // MARK: - 会话

    @SuppressLint("MissingPermission")
    private fun startSession(device: BluetoothDevice) {
        if (sessionJob?.isActive == true) return

        // 铁律：建 L2CAP 之前先停扫描
        stopScanInternal()
        setState(LinkState.CONNECTING)
        log("命中近场阈值，开始读取 PSM 并建立 L2CAP：${device.address}")

        sessionJob = scope.launch {
            try {
                runSession(device)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                log("会话异常：${error.message}")
                connectAttempt += 1
                val backoff = min(
                    RECONNECT_MAX_MS,
                    RECONNECT_BASE_MS shl min(connectAttempt, 4)
                )
                nextConnectAtMs = SystemClock.elapsedRealtime() + backoff
                log("${backoff}ms 后允许重连（第 $connectAttempt 次失败）")
                setState(LinkState.STANDBY)
            } finally {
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
                        beginScan(lowPower = true)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runSession(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        val (psm, gatt) = readPsmViaGatt(device)
        gattHolder = gatt
        log("读到 PSM=$psm（大端 2 字节），GATT 保持连接以承托 L2CAP 的 ACL")

        // GATT → L2CAP 切换留一点窗口，避免基带资源竞争
        delay(250)

        val channel = device.createInsecureL2capChannel(psm)
        socket = channel
        channel.connect()
        log("L2CAP 已连接，开始三步 HELLO_AUTH")

        setState(LinkState.HANDSHAKING)
        lastInboundAt = SystemClock.elapsedRealtime()

        val androidNonce = CryptoEngine.randomBytes(NXLinkProtocol.HANDSHAKE_NONCE_BYTES)
        pendingAndroidNonce = androidNonce
        val step1 = HelloAuthMessage(
            step = 1,
            role = "android",
            deviceId = deviceId,
            deviceName = deviceName,
            nonceB64 = CryptoEngine.base64(androidNonce),
            authHmacB64 = null
        )
        writeFrame(FrameType.HELLO_AUTH, step1.toJsonBytes())

        connectAttempt = 0
        startHeartbeat()
        readLoop(channel)
        log("对端关闭 L2CAP 通道")
    }

    @SuppressLint("MissingPermission")
    private suspend fun readPsmViaGatt(device: BluetoothDevice): Pair<Int, BluetoothGatt> =
        withTimeout(GATT_TIMEOUT_MS) {
        suspendCancellableCoroutine<Pair<Int, BluetoothGatt>> { continuation ->
            var gatt: BluetoothGatt? = null

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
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
                        // 关键：GATT 连接必须保持到 L2CAP 会话结束，否则 close() 会拆掉 ACL 链路，
                        // 把刚建立的 L2CAP CoC 一起带走（实测 0.65s 后必断）。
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
                    log("收到文本 SHA-256 不一致，丢弃 clipId=${message.clipId}")
                    return
                }
                val bytes = message.text.toByteArray(Charsets.UTF_8).size
                log("收到对端文本 $bytes 字节")
                listener.onClipReceived(message.text)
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

            else -> log("忽略帧 ${frame.type}（本工单未启用）")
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

                val key = CryptoEngine.deriveSessionKey(masterKey, macNonce, androidNonce)
                val expected = CryptoEngine.authHmacBase64(key, deviceId)
                val received = hello.authHmacB64
                    ?: throw NXProtocolException("step2 缺少 authHmacB64")
                if (!CryptoEngine.verifyAuthHmac(expected, received)) {
                    throw NXProtocolException("Mac 身份校验失败（双端 masterKey 不一致？）")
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

                setState(LinkState.ACTIVE)
                listener.onPeerVerified(hello.deviceName.ifEmpty { hello.deviceId }, hello.deviceId)
                log("双向鉴别通过，进入 ACTIVE，开始剪贴板同步")
                // 注意：ACTIVE 期间不并发扫描。WCN785x 在 L2CAP 会话建立后继续扫描会抢占射频窗口
                // 导致链路被拆，远场判定改由「L2CAP 断开 → STANDBY → 低占空比扫描」承担。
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
                    log("心跳超时（${idle}ms 无入站数据），断开")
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

    // MARK: - 写入

    private suspend fun writeFrame(type: FrameType, plaintext: ByteArray): Boolean =
        writeMutex.withLock {
            val output = try {
                socket?.outputStream
            } catch (error: IOException) {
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

    // MARK: - 关闭

    private fun closeSession(reason: String, next: LinkState) {
        log("关闭会话：$reason")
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

    // MARK: - 蓝牙开关广播

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> {
                    log("蓝牙已打开，恢复扫描")
                    if (running) beginScan(lowPower = state == LinkState.STANDBY)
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
