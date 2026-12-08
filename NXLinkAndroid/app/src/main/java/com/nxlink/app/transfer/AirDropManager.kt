package com.nxlink.app.transfer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class TransferProgress(
    val transferId: String,
    val title: String,
    val direction: String,
    val transport: String,
    val progress: Float,
    val speedLabel: String = "",
    val batchLabel: String = "",
    val thumbnailPath: String? = null,
    val completed: Boolean = false,
    val error: String? = null
)

class AirDropManager(
    private val context: Context,
    private val clientProvider: () -> BleProximityClient?,
    private val syncMacClipImagesProvider: () -> Boolean = { true },
    private val onOutboundProgress: (TransferProgress?) -> Unit,
    private val onInboundProgress: (TransferProgress?) -> Unit,
    private val onFileReceived: (String, String, Long, Uri?, Boolean) -> Unit,
    private val onFileSent: (String, String, Long, Uri?, Uri?) -> Unit,
    private val onChannelChanged: (ActiveChannel, String?, Boolean) -> Unit = { _, _, _ -> }
) {
    companion object {
        private const val TAG = "NXLinkAirDrop"
        private const val BLE_CHUNK_BYTES = 16_384
        private const val RFCOMM_CHUNK_BYTES = 32_768
        private const val RFCOMM_BUFFER_BYTES = 65_536
        private const val TCP_CHUNK_BYTES = 245_760
        private const val TCP_CONNECT_TIMEOUT_MS = 1_800
        private const val TCP_PROBE_TIMEOUT_MS = 1_200
        private const val TCP_RACE_TIMEOUT_MS = 2_200L
        private const val CHANNEL_PROBE_TIMEOUT_MS = 1_500L
        private const val CHANNEL_PROBE_SOCKET_TIMEOUT_MS = 1_200
        private const val OUTBOUND_INITIAL_TCP_WAIT_MS = 2_500L
        private const val TCP_PROBE_LEN = 16
        private const val DECISION_TIMEOUT_MS = 20_000L
        private const val INBOUND_IDLE_TIMEOUT_MS = 60_000L
        private const val MAX_SENT_THUMBS = 60

        fun formatSpeed(bytesPerSec: Double): String = when {
            bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024 * 1024))
            bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024)
            bytesPerSec > 0 -> String.format("%.0f B/s", bytesPerSec)
            else -> ""
        }

        fun isTailscaleIpv4(ip: String): Boolean = TransportNegotiation.isTailscaleIpv4(ip)

        fun expectedTcpProbe(sessionKey: ByteArray, transferId: String): ByteArray =
            CryptoEngine.authHmac(sessionKey, "TCP:$transferId").copyOf(TCP_PROBE_LEN)
    }

    private class SlidingSpeedMeter {
        private val samples = ArrayDeque<Pair<Long, Long>>()
        private var smoothed = 0.0
        private val windowMs = 1_500L
        private val alpha = 0.35

        fun reset(nowMs: Long, bytes: Long) {
            samples.clear()
            samples.addLast(nowMs to bytes)
            smoothed = 0.0
        }

        fun sample(nowMs: Long, bytes: Long): Double {
            samples.addLast(nowMs to bytes)
            val cutoff = nowMs - windowMs
            while (samples.size > 2 && samples[1].first <= cutoff) {
                samples.removeFirst()
            }
            val first = samples.firstOrNull() ?: return smoothed
            val dtMs = nowMs - first.first
            if (dtMs < 80L) return smoothed
            val delta = (bytes - first.second).coerceAtLeast(0L)
            val instant = delta * 1000.0 / dtMs
            smoothed = if (smoothed <= 0.0) instant else (smoothed * (1.0 - alpha) + instant * alpha)
            return smoothed
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTransfers = AtomicInteger(0)
    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val probeServerLock = Any()
    private var probeServerSocket: ServerSocket? = null
    private var probeAcceptJob: Job? = null
    private var channelProbeJob: Job? = null
    private val channelTruthLock = Any()
    private var localChannelTruth: ChannelTruth? = null
    private var peerChannelTruth: ChannelTruth? = null
    @Volatile private var lastObservedApIsolation = false

    private data class OutboundFile(
        val descriptor: TransferFileDescriptor,
        val localFile: File,
        val openUri: Uri?,
        val thumbUri: Uri?
    )

    private class PendingOutbound(
        val transferId: String,
        val files: List<OutboundFile>,
        val serverSocket: ServerSocket?,
        val decisionDeferred: CompletableDeferred<TransferDecisionMessage> = CompletableDeferred(),
        val initialSocketDeferred: CompletableDeferred<Socket?> = CompletableDeferred()
    ) {
        val stateLock = Any()
        val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        var acceptJob: Job? = null
        @Volatile var upgradedSocket: Socket? = null
        @Volatile var rfcommSocket: BluetoothSocket? = null
        @Volatile var upgradeReady: Boolean = false
        @Volatile var upgradeEpoch: Int = 0
        @Volatile var pendingRewindOffsets: List<Long>? = null
        @Volatile var pendingDowngradeOffsets: List<Long>? = null
        @Volatile var failedError: String? = null
        @Volatile var cancelled: Boolean = false
        @Volatile var lastAckAtMs: Long = SystemClock.elapsedRealtime()
        val ackedFiles = ConcurrentHashMap<Int, StreamAckMessage>()
        val notifiedSentFiles = ConcurrentHashMap.newKeySet<Int>()
    }

    private enum class InboundFileState { WRITING, VERIFYING, FINALIZED }

    private class InboundSession(
        val offer: TransferOfferMessage,
        @Volatile var transport: String,
        val tempDir: File,
        val startedAtMs: Long = SystemClock.elapsedRealtime()
    ) {
        val totalBytes: Long = offer.files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        @Volatile var lastActivityMs: Long = startedAtMs
        @Volatile var tcpSocket: Socket? = null
        @Volatile var rfcommSocket: BluetoothSocket? = null
        @Volatile var probingUpgrade: Boolean = false
        @Volatile var aborted: Boolean = false
        val tcpWriteMutex = Mutex()
        var receivedBytes: Long = 0L
        var completedFiles: Int = 0
        var inFlightFinalizations: Int = 0
        var lastProgressEmitMs: Long = 0L
        val speedMeter = SlidingSpeedMeter().apply { reset(startedAtMs, 0L) }
        val fileOutputs = HashMap<Int, RandomAccessFile>()
        val fileTemps = HashMap<Int, File>()
        val intervals = HashMap<Int, ByteIntervalSet>()
        val fileStates = HashMap<Int, InboundFileState>()
        val finalizedFiles = HashSet<Int>()

        init {
            for (desc in offer.files) {
                intervals[desc.fileIndex] = ByteIntervalSet(desc.sizeBytes)
                fileStates[desc.fileIndex] = InboundFileState.WRITING
            }
        }

        fun contiguousOffsetsLocked(): List<Long> =
            offer.files.sortedBy { it.fileIndex }.map { desc ->
                if (finalizedFiles.contains(desc.fileIndex)) desc.sizeBytes
                else intervals[desc.fileIndex]?.contiguousOffset ?: 0L
            }

        fun allFilesReachedSizeLocked(): Boolean =
            offer.files.all { desc ->
                finalizedFiles.contains(desc.fileIndex) || intervals[desc.fileIndex]?.isComplete == true
            }

        fun allFilesFinalizedLocked(): Boolean =
            offer.files.all { finalizedFiles.contains(it.fileIndex) }
    }

    private val pendingOutbound = ConcurrentHashMap<String, PendingOutbound>()
    private val inboundSessions = ConcurrentHashMap<String, InboundSession>()
    private val outboundQueue = Channel<List<Uri>>(Channel.UNLIMITED)
    private val queuedBatches = AtomicInteger(0)
    private val inboundChunkQueue = Channel<StreamChunkSlice>(128)

    init {
        scope.launch {
            for (uris in outboundQueue) {
                queuedBatches.decrementAndGet().coerceAtLeast(0)
                runCatching { processSendUris(uris) }
                    .onFailure { Log.w(TAG, "outbound queue error: ${it.message}") }
            }
        }
        scope.launch {
            for (slice in inboundChunkQueue) {
                runCatching { handleInboundChunk(slice) }
                    .onFailure { Log.w(TAG, "inbound chunk error: ${it.message}") }
            }
        }
        scope.launch {
            while (isActive) {
                delay(5_000L)
                val now = SystemClock.elapsedRealtime()
                for (session in inboundSessions.values) {
                    val stale = synchronized(session) {
                        !session.aborted && session.inFlightFinalizations == 0 && (now - session.lastActivityMs > INBOUND_IDLE_TIMEOUT_MS)
                    }
                    if (stale) {
                        Log.w(TAG, "接收会话超时清理 transfer=${session.offer.transferId}")
                        abortInboundSession(session, "接收超时")
                    }
                }
            }
        }
    }

    fun startNetworkMonitor() {
        ensureProbeListener()
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        if (networkCallback == null) {
            val wifiCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleNetworkReprobe()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleNetworkReprobe()
                override fun onLost(network: Network) = scheduleNetworkReprobe()
            }
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            runCatching {
                cm.registerNetworkCallback(wifiReq, wifiCb)
                networkCallback = wifiCb
            }
        }
        if (defaultNetworkCallback == null) {
            val defCb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleNetworkReprobe()
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = scheduleNetworkReprobe()
                override fun onLost(network: Network) = scheduleNetworkReprobe()
            }
            runCatching {
                cm.registerDefaultNetworkCallback(defCb)
                defaultNetworkCallback = defCb
            }
        }
    }

    private fun scheduleNetworkReprobe() {
        lastObservedApIsolation = false
        reprobeNetworkChannel(resetPeerTruth = true, delayMs = 350L)
    }

    fun localProbeTcpPort(): Int? {
        ensureProbeListener()
        return synchronized(probeServerLock) {
            probeServerSocket?.takeIf { !it.isClosed }?.localPort
        }
    }

    private fun ensureProbeListener() {
        synchronized(probeServerLock) {
            val existing = probeServerSocket
            if (existing != null && !existing.isClosed) return
            val ss = runCatching {
                ServerSocket(0).apply {
                    reuseAddress = true
                    soTimeout = 0
                }
            }.getOrNull() ?: return
            probeServerSocket = ss
            probeAcceptJob?.cancel()
            probeAcceptJob = scope.launch(Dispatchers.IO) {
                while (isActive && !ss.isClosed) {
                    val accepted = runCatching { ss.accept() }.getOrNull() ?: break
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            accepted.tcpNoDelay = true
                            accepted.soTimeout = CHANNEL_PROBE_SOCKET_TIMEOUT_MS
                            val challenge = ByteArray(CryptoEngine.PROBE_PACKET_BYTES)
                            val masterKey = clientProvider()?.activeMasterKey()
                            if (masterKey != null && readExact(accepted.getInputStream(), challenge) == CryptoEngine.PROBE_PACKET_BYTES) {
                                val reply = CryptoEngine.makeProbeResponse(challenge, masterKey)
                                if (reply != null) {
                                    accepted.getOutputStream().write(reply)
                                    accepted.getOutputStream().flush()
                                }
                            }
                        }
                        runCatching { accepted.close() }
                    }
                }
            }
        }
    }

    fun shutdown() {
        channelProbeJob?.cancel()
        channelProbeJob = null
        synchronized(probeServerLock) {
            probeAcceptJob?.cancel()
            probeAcceptJob = null
            runCatching { probeServerSocket?.close() }
            probeServerSocket = null
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        networkCallback?.let { cb ->
            networkCallback = null
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        defaultNetworkCallback?.let { cb ->
            defaultNetworkCallback = null
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
    }

    fun resetChannelTruth() {
        channelProbeJob?.cancel()
        channelProbeJob = null
        synchronized(channelTruthLock) {
            localChannelTruth = null
            peerChannelTruth = null
        }
        lastObservedApIsolation = false
        onChannelChanged(ActiveChannel.NONE, null, false)
    }

    fun onPeerPingPong(msg: PingPongMessage) {
        val peerTruth = TransportNegotiation.truthFromWire(msg.reportedChannel, msg.apIsolated) ?: return
        val client = clientProvider()
        if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) return
        val reconciled = synchronized(channelTruthLock) {
            peerChannelTruth = peerTruth
            val local = localChannelTruth
            val effectiveLocal = if (local?.reportedChannel == TransportNegotiation.CHANNEL_USB && peerTruth.reportedChannel != TransportNegotiation.CHANNEL_USB) {
                localChannelTruth = null
                null
            } else {
                local
            }
            if (effectiveLocal != null) TransportNegotiation.reconcileChannelTruth(effectiveLocal, peerTruth) else peerTruth
        }
        lastObservedApIsolation = reconciled.apIsolated
        onChannelChanged(reconciled.channel, reconciled.hint, reconciled.apIsolated)
    }

    fun reprobeNetworkChannel(resetPeerTruth: Boolean = true, delayMs: Long = 0L) {
        channelProbeJob?.cancel()
        val client = clientProvider()
        if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
            resetChannelTruth()
            return
        }
        if (resetPeerTruth) {
            synchronized(channelTruthLock) {
                peerChannelTruth = null
            }
        }
        channelProbeJob = scope.launch(Dispatchers.IO) {
            if (delayMs > 0L) delay(delayMs)
            ensureProbeListener()
            val snap = collectLocalIpSnapshot()
            val wifiNet = activeWifiNetwork()
            val peerPort = client.peerTcpPort
            val peerLanIps = client.peerLanIps
            val peerVpnIps = client.peerVpnIps
            val canTryTcp = peerPort > 0 && (wifiNet != null || snap.lanIps.isNotEmpty() || snap.vpnIps.isNotEmpty())
            val candidates = if (canTryTcp) {
                TransportNegotiation.rankTcpCandidates(
                    peerLanIps = peerLanIps,
                    peerVpnIps = peerVpnIps,
                    localLanIps = snap.lanIps,
                    hasWifiNetwork = wifiNet != null
                )
            } else emptyList()
            val reached = if (canTryTcp && candidates.isNotEmpty()) {
                raceReachabilityTcpProbe(candidates, wifiNet, peerPort, client.activeMasterKey())
            } else null
            if (client.currentState != BleProximityClient.LinkState.ACTIVE) return@launch
            val localTruth = TransportNegotiation.evaluateLocalProbe(
                reachedCandidate = reached,
                localLanIps = snap.lanIps,
                peerLanIps = peerLanIps,
                hasLocalWifi = wifiNet != null,
                probedTcp = canTryTcp && candidates.isNotEmpty()
            )
            Log.i(TAG, "通道探测完成 local=${localTruth.reportedChannel} apIso=${localTruth.apIsolated} localLan=${snap.lanIps.size} peerPort=$peerPort candidates=${candidates.size}")
            publishLocalChannelTruth(client, localTruth, sendPing = true, localSnap = snap)
        }
    }

    private fun publishLocalChannelTruth(
        client: BleProximityClient,
        localTruth: ChannelTruth,
        sendPing: Boolean,
        localSnap: LocalIpSnapshot? = null
    ) {
        val reconciled = synchronized(channelTruthLock) {
            localChannelTruth = localTruth
            TransportNegotiation.reconcileChannelTruth(localTruth, peerChannelTruth)
        }
        lastObservedApIsolation = reconciled.apIsolated
        if (sendPing) {
            val snap = localSnap ?: collectLocalIpSnapshot()
            client.sendChannelPing(localTruth.reportedChannel, localTruth.apIsolated, snap.lanIps, snap.vpnIps)
        } else {
            client.updateLocalChannelTruth(localTruth.reportedChannel, localTruth.apIsolated)
        }
        onChannelChanged(reconciled.channel, reconciled.hint, reconciled.apIsolated)
    }

    private suspend fun raceReachabilityTcpProbe(
        candidates: List<TcpProbeCandidate>,
        wifiNetwork: Network?,
        port: Int,
        masterKey: ByteArray
    ): TcpProbeCandidate? = withContext(Dispatchers.IO) {
        TransportNegotiation.raceCandidates(
            candidates = candidates,
            overallTimeoutMs = CHANNEL_PROBE_TIMEOUT_MS,
            loopbackHeadStartMs = 60L,
            probe = { candidate ->
                val net = if (candidate.preferWifiNetwork) wifiNetwork else null
                if (probeTcpConnect(candidate.ip, port, net, masterKey)) true
                else if (net != null && !candidate.isLoopback && probeTcpConnect(candidate.ip, port, null, masterKey)) true
                else null
            },
            cleanup = {}
        )?.first
    }

    private suspend fun probeTcpConnect(ip: String, port: Int, network: Network?, masterKey: ByteArray): Boolean {
        val sock = Socket()
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { sock.close() }
        }
        return try {
            network?.bindSocket(sock)
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(ip, port), CHANNEL_PROBE_SOCKET_TIMEOUT_MS)
            sock.soTimeout = CHANNEL_PROBE_SOCKET_TIMEOUT_MS
            val challenge = CryptoEngine.makeProbeChallenge()
            sock.getOutputStream().write(challenge)
            sock.getOutputStream().flush()
            val response = ByteArray(CryptoEngine.PROBE_PACKET_BYTES)
            readExact(sock.getInputStream(), response) == CryptoEngine.PROBE_PACKET_BYTES &&
                CryptoEngine.verifyProbeResponse(challenge, response, masterKey)
        } catch (_: Exception) {
            false
        } finally {
            cancelHandle?.dispose()
            runCatching { sock.close() }
        }
    }

    fun collectLocalIpSnapshot(): LocalIpSnapshot {
        val entries = ArrayList<Pair<String, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return LocalIpSnapshot(emptyList(), emptyList())
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { entries.add(iface.name to it) }
                    }
                }
            }
        }
        return TransportNegotiation.classifyInterfaceIps(entries)
    }

    fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val q = queuedBatches.incrementAndGet()
        if (activeTransfers.get() > 0) {
            onOutboundProgress(
                TransferProgress(
                    "queue_$q",
                    "已加入发送队列（共 ${uris.size} 项）",
                    "排队中",
                    "等待当前任务完成",
                    0.02f,
                    batchLabel = "队列 +$q"
                )
            )
        }
        outboundQueue.trySend(uris)
    }

    private fun acquireTransferLocks() {
        if (activeTransfers.incrementAndGet() != 1) return
        synchronized(wakeLockLock) {
            if (wakeLock == null) {
                val pm = context.getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NXLink:TransferWake")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire(30 * 60 * 1000L) }
                }
            }
            if (wifiLock == null && activeWifiNetwork() != null) {
                val wm = context.applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NXLink:TransferWifi")?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire() }
                }
            }
        }
    }

    private fun releaseTransferLocks() {
        if (activeTransfers.decrementAndGet() > 0) return
        activeTransfers.set(0)
        synchronized(wakeLockLock) {
            wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
            wakeLock = null
            wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
            wifiLock = null
        }
    }

    private suspend fun processSendUris(uris: List<Uri>) {
        var client = clientProvider()
        if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
            val waitDeadline = SystemClock.elapsedRealtime() + 6_000L
            while (SystemClock.elapsedRealtime() < waitDeadline) {
                delay(200L)
                client = clientProvider()
                if (client != null && client.currentState == BleProximityClient.LinkState.ACTIVE) break
            }
        }
        if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
            onOutboundProgress(TransferProgress("err", "请先连接到 Mac", "正在发送", "未连接", 0f, error = "当前未连接到 Mac"))
            return
        }
        val key = client.activeSessionKey() ?: return
        acquireTransferLocks()
        client.requestHighSpeedLink(true)
        val transferId = UUID.randomUUID().toString().lowercase()
        val stagingDir = File(context.cacheDir, "airdrop_out/$transferId").apply { mkdirs() }
        val stagedFiles = ArrayList<OutboundFile>()

        try {
            onOutboundProgress(TransferProgress(transferId, "正在准备 ${uris.size} 个项目…", "正在发送", "准备中", 0.02f))
            uris.forEach { uri ->
                val denseIdx = stagedFiles.size
                val (rawName, mime) = queryMeta(uri)
                val safeName = NXLinkProtocol.sanitizeFileName(rawName, denseIdx)
                val dest = File(stagingDir, "${denseIdx}_$safeName")
                var size = 0L
                val sha: String

                val fromShareStage = uri.scheme == "file" && uri.path?.contains("/share_stage/") == true
                if (fromShareStage && uri.path != null) {
                    val srcFile = File(uri.path!!)
                    val parentDir = srcFile.parentFile
                    val moved = srcFile.renameTo(dest)
                    if (!moved) {
                        FileInputStream(srcFile).use { input ->
                            BufferedOutputStream(FileOutputStream(dest), 65_536).use { out ->
                                input.copyTo(out, 65_536)
                            }
                        }
                        runCatching { srcFile.delete() }
                    }
                    if (parentDir != null && parentDir.listFiles()?.isEmpty() == true) {
                        runCatching { parentDir.delete() }
                    }
                    size = dest.length()
                    sha = sha256File(dest)
                } else {
                    val digest = MessageDigest.getInstance("SHA-256")
                    val stream = if (uri.scheme == "file" && uri.path != null) FileInputStream(File(uri.path!!))
                    else context.contentResolver.openInputStream(uri)
                    stream?.use { input ->
                        BufferedOutputStream(FileOutputStream(dest), 65_536).use { out ->
                            val buf = ByteArray(65_536)
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r); digest.update(buf, 0, r); size += r
                            }
                        }
                    } ?: return@forEach
                    sha = digest.digest().joinToString("") { "%02x".format(it) }
                }

                if (size < 0L || size > NXLinkProtocol.MAX_SINGLE_FILE_BYTES) {
                    throw IllegalStateException("单文件超过 4GB 协议上限")
                }

                val openUri = if (uri.scheme == "content") uri else null
                val thumbUri = generateSentThumbnail(dest, mime, transferId, denseIdx)
                stagedFiles.add(
                    OutboundFile(
                        TransferFileDescriptor(denseIdx, safeName, mime, size, sha),
                        dest,
                        openUri,
                        thumbUri
                    )
                )
            }
            if (stagedFiles.isEmpty()) { onOutboundProgress(null); return }
            pruneSentThumbnails()

            val firstThumbPath = stagedFiles.firstOrNull { it.thumbUri?.path != null }?.thumbUri?.path
                ?: stagedFiles.firstOrNull { it.descriptor.mimeType.startsWith("image/") }?.localFile?.absolutePath
            val (lanIps, vpnIps) = collectLocalIps()
            var serverSocket: ServerSocket? = null
            var tcpPort = 0
            runCatching {
                val ss = ServerSocket(0)
                ss.soTimeout = 0
                ss.receiveBufferSize = 512 * 1024
                serverSocket = ss
                tcpPort = ss.localPort
            }

            val pending = PendingOutbound(transferId, stagedFiles, serverSocket)
            pendingOutbound[transferId] = pending

            if (serverSocket != null) {
                val ss = serverSocket!!
                val expectedProbe = expectedTcpProbe(key, transferId)
                pending.acceptJob = scope.launch {
                    while (isActive && !ss.isClosed) {
                        val accepted = runCatching { ss.accept() }.getOrNull() ?: break
                        val verified = verifyAcceptedSocket(accepted, expectedProbe)
                        if (verified != null) {
                            launchOutboundTcpReader(verified, key, pending)
                            if (!pending.initialSocketDeferred.complete(verified)) {
                                synchronized(pending.stateLock) {
                                    pending.upgradedSocket?.let { runCatching { it.close() } }
                                    pending.upgradedSocket = verified
                                }
                                pending.wakeSignal.trySend(Unit)
                            }
                        }
                    }
                    pending.initialSocketDeferred.complete(null)
                }
            } else {
                pending.initialSocketDeferred.complete(null)
            }

            val offer = TransferOfferMessage(transferId, "airdrop_files", true, tcpPort, lanIps, vpnIps, stagedFiles.map { it.descriptor })
            val displayTitle = if (stagedFiles.size == 1) stagedFiles[0].descriptor.fileName else "${stagedFiles[0].descriptor.fileName} 等 ${stagedFiles.size} 项"
            onOutboundProgress(TransferProgress(transferId, displayTitle, "正在发送", "协商中", 0.04f, batchLabel = batchTag(0, stagedFiles.size), thumbnailPath = firstThumbPath))

            if (!client.sendTransferOffer(offer)) throw IllegalStateException("发送传输请求失败")
            val decision = withTimeoutOrNull(DECISION_TIMEOUT_MS) { pending.decisionDeferred.await() }
                ?: throw IllegalStateException("Mac 响应超时")
            if (!decision.accepted) throw IllegalStateException(decision.reason ?: "对方已拒绝")

            val initialSock = if (decision.reason == "tcp") {
                withTimeoutOrNull(OUTBOUND_INITIAL_TCP_WAIT_MS) { pending.initialSocketDeferred.await() }
            } else {
                pending.initialSocketDeferred.complete(null)
                null
            }

            val initialRfcomm = if (initialSock == null && (decision.reason == "rfcomm" || decision.reason == "tcp")) {
                val addr = client.peerBtClassicAddr
                val ch = client.peerRfcommChannel
                if (!addr.isNullOrEmpty() && ch > 0) {
                    connectVerifiedRfcomm(addr, ch, key, transferId)?.also { rf ->
                        pending.rfcommSocket = rf
                        launchOutboundRfcommReader(rf, key, pending)
                    }
                } else null
            } else null

            val outboundTruth = when {
                initialSock != null && initialSock.inetAddress?.isLoopbackAddress == true ->
                    ChannelTruth(ActiveChannel.USB, false, TransportNegotiation.CHANNEL_USB, ActiveChannel.USB.badge, null)
                initialSock != null ->
                    ChannelTruth(ActiveChannel.WIFI, false, TransportNegotiation.CHANNEL_WIFI, ActiveChannel.WIFI.badge, null)
                else -> TransportNegotiation.evaluateLocalProbe(
                    reachedCandidate = null,
                    localLanIps = lanIps,
                    peerLanIps = client.peerLanIps,
                    hasLocalWifi = activeWifiNetwork() != null,
                    probedTcp = tcpPort > 0
                )
            }
            publishLocalChannelTruth(client, outboundTruth, sendPing = true)

            val startedAt = SystemClock.elapsedRealtime()
            val totalBytes = stagedFiles.sumOf { it.descriptor.sizeBytes }.coerceAtLeast(1L)
            if (initialSock == null && initialRfcomm == null && totalBytes > NXLinkProtocol.MAX_BLE_TOTAL_BYTES) {
                throw IllegalStateException("文件超过 100MB，请插 USB 或连 Wi-Fi")
            }

            val finalLabel = streamOutbound(client, key, pending, initialSock, initialRfcomm, displayTitle, firstThumbPath, startedAt, totalBytes)

            val elapsedSec = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(50L)) / 1000.0
            val avgSpeed = formatSpeed(totalBytes / elapsedSec)
            Log.i(TAG, "发送并确认完成 count=${stagedFiles.size} bytes=$totalBytes speed=$avgSpeed via=$finalLabel")

            onOutboundProgress(TransferProgress(transferId, displayTitle, "已发送", finalLabel, 1f, avgSpeed, batchTag(stagedFiles.size, stagedFiles.size), firstThumbPath, completed = true))
        } catch (e: Exception) {
            Log.w(TAG, "sendUris failed: ${e.message}")
            val errMsg = e.message ?: "发送失败"
            onOutboundProgress(TransferProgress(transferId, if (errMsg == "已取消") "已取消" else "传输未完成", if (errMsg == "已取消") "已取消" else "正在发送", if (errMsg == "已取消") "已取消" else "失败", 0f, error = errMsg))
        } finally {
            pendingOutbound.remove(transferId)?.let { p ->
                p.acceptJob?.cancel()
                p.serverSocket?.let { runCatching { it.close() } }
                p.upgradedSocket?.let { runCatching { it.close() } }
                p.rfcommSocket?.let { runCatching { it.close() } }
            }
            runCatching { stagingDir.deleteRecursively() }
            releaseTransferLocks()
        }
    }

    private fun launchOutboundRfcommReader(rf: BluetoothSocket, key: ByteArray, pending: PendingOutbound) {
        scope.launch(Dispatchers.IO) {
            try {
                val decoder = FrameDecoder(65_536)
                val buf = ByteArray(RFCOMM_BUFFER_BYTES)
                val input = BufferedInputStream(rf.inputStream, RFCOMM_BUFFER_BYTES)
                while (isActive && pendingOutbound.containsKey(pending.transferId)) {
                    val r = input.read(buf)
                    if (r < 0) break
                    if (r == 0) continue
                    for (frame in decoder.append(buf, 0, r)) {
                        val plain = runCatching { CryptoEngine.open(frame.payload, key) }.getOrNull() ?: continue
                        when (frame.type) {
                            FrameType.STREAM_ACK -> onStreamAck(StreamAckMessage.parse(plain))
                            FrameType.TRANSFER_UPGRADE -> onTransferUpgrade(TransferUpgradeMessage.parse(plain))
                            FrameType.TRANSFER_CANCEL -> onTransferCancel(TransferCancelMessage.parse(plain))
                            else -> Unit
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun launchOutboundTcpReader(sock: Socket, key: ByteArray, pending: PendingOutbound) {
        scope.launch(Dispatchers.IO) {
            try {
                val decoder = FrameDecoder(65_536)
                val buf = ByteArray(16_384)
                val input = sock.getInputStream()
                while (isActive && pendingOutbound.containsKey(pending.transferId)) {
                    val r = input.read(buf)
                    if (r < 0) break
                    if (r == 0) continue
                    for (frame in decoder.append(buf, 0, r)) {
                        val plain = runCatching { CryptoEngine.open(frame.payload, key) }.getOrNull() ?: continue
                        when (frame.type) {
                            FrameType.STREAM_ACK -> onStreamAck(StreamAckMessage.parse(plain))
                            FrameType.TRANSFER_UPGRADE -> onTransferUpgrade(TransferUpgradeMessage.parse(plain))
                            FrameType.TRANSFER_CANCEL -> onTransferCancel(TransferCancelMessage.parse(plain))
                            else -> Unit
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun verifyAcceptedSocket(s: Socket, expectedProbe: ByteArray): Socket? {
        return try {
            s.tcpNoDelay = true
            s.sendBufferSize = 512 * 1024
            s.soTimeout = TCP_PROBE_TIMEOUT_MS
            val peerProbe = ByteArray(TCP_PROBE_LEN)
            if (readExact(s.getInputStream(), peerProbe) != TCP_PROBE_LEN || !CryptoEngine.constantTimeEquals(expectedProbe, peerProbe)) {
                runCatching { s.close() }
                return null
            }
            s.getOutputStream().write(expectedProbe)
            s.getOutputStream().flush()
            s.soTimeout = 0
            s
        } catch (_: Exception) {
            runCatching { s.close() }
            null
        }
    }

    private suspend fun streamOutbound(
        client: BleProximityClient,
        key: ByteArray,
        pending: PendingOutbound,
        initialSock: Socket?,
        initialRfcomm: BluetoothSocket?,
        displayTitle: String,
        thumbPath: String?,
        startedAt: Long,
        totalBytes: Long
    ): String = withContext(Dispatchers.IO) {
        var activeSock: Socket? = initialSock
        var tcpOut: OutputStream? = activeSock?.getOutputStream()
        var activeRfcomm: BluetoothSocket? = initialRfcomm
        var rfcommOut: OutputStream? = runCatching { activeRfcomm?.outputStream?.let { BufferedOutputStream(it, RFCOMM_BUFFER_BYTES) } }.getOrNull()
        var rfcommPauseHeld = false
        if (activeRfcomm != null && rfcommOut != null) {
            client.beginRfcommTransfer()
            rfcommPauseHeld = true
        }
        var transportLabel = when {
            activeSock != null -> "高速通道"
            activeRfcomm != null -> "蓝牙"
            else -> "蓝牙"
        }
        val tcpBuf = ByteArray(TCP_CHUNK_BYTES)
        val rfcommBuf = ByteArray(RFCOMM_CHUNK_BYTES)
        val bleBuf = ByteArray(BLE_CHUNK_BYTES)

        var cursorFileIdx = 0
        var cursorOffset = 0L
        var currentRaf: RandomAccessFile? = null
        var currentRafIdx = -1
        var sentAllOnce = false
        var halfClosedTcp = false
        var lastEmit = 0L
        val speedMeter = SlidingSpeedMeter().apply { reset(startedAt, 0L) }

        fun closeCurrentRaf() {
            currentRaf?.let { runCatching { it.close() } }
            currentRaf = null
            currentRafIdx = -1
        }

        fun applyRewind(offsets: List<Long>) {
            if (offsets.size != pending.files.size) return
            closeCurrentRaf()
            for (i in pending.files.indices) {
                val sz = pending.files[i].descriptor.sizeBytes
                val off = offsets[i].coerceIn(0L, sz)
                if (off < sz || (sz == 0L && pending.ackedFiles[i]?.verified != true)) {
                    cursorFileIdx = i
                    cursorOffset = off
                    sentAllOnce = false
                    halfClosedTcp = false
                    return
                }
            }
            cursorFileIdx = pending.files.size
            cursorOffset = 0L
        }

        fun computeProgressBytes(): Long {
            var done = 0L
            for (i in pending.files.indices) {
                if (i < cursorFileIdx) done += pending.files[i].descriptor.sizeBytes
                else if (i == cursorFileIdx) done += cursorOffset
            }
            return done
        }

        try {
            while (true) {
                pending.failedError?.let { throw IllegalStateException(it) }
                if (pending.files.all { pending.ackedFiles[it.descriptor.fileIndex]?.verified == true }) {
                    return@withContext transportLabel
                }

                var upgraded: Pair<Socket, List<Long>?>? = null
                var downgradeOffsets: List<Long>? = null
                synchronized(pending.stateLock) {
                    if (activeSock == null && pending.upgradeReady && pending.upgradedSocket != null) {
                        val s = pending.upgradedSocket!!
                        pending.upgradedSocket = null
                        pending.upgradeReady = false
                        val rw = pending.pendingRewindOffsets
                        pending.pendingRewindOffsets = null
                        upgraded = s to rw
                    } else if (pending.pendingDowngradeOffsets != null) {
                        downgradeOffsets = pending.pendingDowngradeOffsets
                        pending.pendingDowngradeOffsets = null
                    }
                }

                if (upgraded != null) {
                    val (newSock, rw) = upgraded!!
                    runCatching { activeSock?.close() }
                    activeSock = newSock
                    tcpOut = runCatching { newSock.getOutputStream() }.getOrNull()
                    if (tcpOut != null) {
                        transportLabel = "USB 高速（已热切换）"
                        client.purgeStreamChunks(pending.transferId)
                        if (rw != null) applyRewind(rw)
                        speedMeter.reset(SystemClock.elapsedRealtime(), computeProgressBytes())
                        Log.i(TAG, "传输中热切换至 USB 高速 transfer=${pending.transferId} cursor=$cursorFileIdx:$cursorOffset")
                    }
                } else if (downgradeOffsets != null) {
                    runCatching { activeSock?.close() }
                    activeSock = null
                    tcpOut = null
                    synchronized(pending.stateLock) {
                        pending.upgradeReady = false
                        pending.upgradedSocket?.let { runCatching { it.close() } }
                        pending.upgradedSocket = null
                    }
                    transportLabel = "蓝牙直连（已降级续传）"
                    applyRewind(downgradeOffsets!!)
                    speedMeter.reset(SystemClock.elapsedRealtime(), computeProgressBytes())
                    Log.w(TAG, "收到对端降级回退通知 transfer=${pending.transferId} cursor=$cursorFileIdx:$cursorOffset")
                }

                if (!sentAllOnce && cursorFileIdx < pending.files.size) {
                    val item = pending.files[cursorFileIdx]
                    val desc = item.descriptor

                    if (desc.sizeBytes == 0L) {
                        val res = sendChunk(client, key, pending, desc.fileIndex, 0L, ByteArray(0), activeSock, tcpOut, activeRfcomm, rfcommOut, {
                            runCatching { activeSock?.close() }
                            activeSock = null
                            tcpOut = null
                            synchronized(pending.stateLock) { pending.upgradeReady = false }
                            transportLabel = if (activeRfcomm != null) "蓝牙" else "蓝牙（已降级续传）"
                        }, {
                            runCatching { activeRfcomm?.close() }
                            activeRfcomm = null
                            rfcommOut = null
                            if (rfcommPauseHeld) {
                                rfcommPauseHeld = false
                                client.endRfcommTransfer()
                            }
                            transportLabel = "蓝牙（已降级续传）"
                        })
                        if (res == BleProximityClient.StreamSendResult.CLOSED) throw IllegalStateException(pending.failedError ?: "蓝牙链路中断")
                        if (res == BleProximityClient.StreamSendResult.PURGED) continue
                        cursorFileIdx += 1
                        cursorOffset = 0L
                        continue
                    }

                    if (currentRafIdx != cursorFileIdx) {
                        closeCurrentRaf()
                        currentRaf = RandomAccessFile(item.localFile, "r").apply { seek(cursorOffset) }
                        currentRafIdx = cursorFileIdx
                    }
                    val raf = currentRaf!!
                    val buf = when {
                        tcpOut != null -> tcpBuf
                        rfcommOut != null -> rfcommBuf
                        else -> bleBuf
                    }
                    val r = raf.read(buf)
                    if (r <= 0) {
                        closeCurrentRaf()
                        cursorFileIdx += 1
                        cursorOffset = 0L
                        continue
                    }
                    val slice = if (r == buf.size) buf else buf.copyOf(r)
                    val curOffset = cursorOffset
                    val res = sendChunk(client, key, pending, desc.fileIndex, curOffset, slice, activeSock, tcpOut, activeRfcomm, rfcommOut, {
                        runCatching { activeSock?.close() }
                        activeSock = null
                        tcpOut = null
                        synchronized(pending.stateLock) { pending.upgradeReady = false }
                        transportLabel = if (activeRfcomm != null) "蓝牙" else "蓝牙（已降级续传）"
                        Log.w(TAG, "高速通道中断，降级蓝牙续传 transfer=${pending.transferId}")
                    }, {
                        runCatching { activeRfcomm?.close() }
                        activeRfcomm = null
                        rfcommOut = null
                        if (rfcommPauseHeld) {
                            rfcommPauseHeld = false
                            client.endRfcommTransfer()
                        }
                        transportLabel = "蓝牙（已降级续传）"
                        Log.w(TAG, "经典蓝牙中断，降级 BLE 续传 transfer=${pending.transferId}")
                    })
                    if (res == BleProximityClient.StreamSendResult.CLOSED) throw IllegalStateException(pending.failedError ?: "蓝牙链路中断")
                    if (res == BleProximityClient.StreamSendResult.PURGED) {
                        raf.seek(curOffset)
                        continue
                    }

                    cursorOffset += r
                    if (cursorOffset >= desc.sizeBytes) {
                        closeCurrentRaf()
                        cursorFileIdx += 1
                        cursorOffset = 0L
                    }

                    val now = SystemClock.elapsedRealtime()
                    val progressBytes = computeProgressBytes()
                    if (now - lastEmit >= 280L || progressBytes >= totalBytes) {
                        lastEmit = now
                        val rtSpeed = speedMeter.sample(now, progressBytes)
                        onOutboundProgress(
                            TransferProgress(
                                pending.transferId,
                                displayTitle,
                                "正在发送",
                                transportLabel,
                                (progressBytes.toFloat() / totalBytes).coerceIn(0.05f, 0.99f),
                                formatSpeed(rtSpeed),
                                batchTag(minOf(cursorFileIdx + 1, pending.files.size), pending.files.size),
                                thumbPath
                            )
                        )
                    }
                    continue
                }

                if (!sentAllOnce) {
                    sentAllOnce = true
                    pending.lastAckAtMs = SystemClock.elapsedRealtime()
                    if (activeSock != null && !halfClosedTcp) {
                        halfClosedTcp = true
                        runCatching { tcpOut?.flush() }
                        runCatching { activeSock?.shutdownOutput() }
                    }
                    if (activeRfcomm != null) {
                        runCatching { rfcommOut?.flush() }
                    }
                }

                val pendingMaxBytes = pending.files
                    .filter { pending.ackedFiles[it.descriptor.fileIndex]?.verified != true }
                    .maxOfOrNull { it.descriptor.sizeBytes } ?: 0L
                val ackTimeoutMs = maxOf(20_000L, 15_000L + (pendingMaxBytes / 15_000_000L) * 1000L)
                if (SystemClock.elapsedRealtime() - pending.lastAckAtMs > ackTimeoutMs) {
                    throw IllegalStateException("等待 Mac 校验确认超时")
                }

                withTimeoutOrNull(250L) { pending.wakeSignal.receive() }
            }
            @Suppress("UNREACHABLE_CODE")
            transportLabel
        } finally {
            closeCurrentRaf()
            if (rfcommPauseHeld) {
                rfcommPauseHeld = false
                client.endRfcommTransfer()
            }
            runCatching { activeSock?.close() }
            runCatching { activeRfcomm?.close() }
        }
    }

    private suspend fun sendChunk(
        client: BleProximityClient,
        key: ByteArray,
        pending: PendingOutbound,
        fileIndex: Int,
        offset: Long,
        slice: ByteArray,
        activeSock: Socket?,
        tcpOut: OutputStream?,
        activeRfcomm: BluetoothSocket?,
        rfcommOut: OutputStream?,
        onTcpDropped: () -> Unit,
        onRfcommDropped: () -> Unit
    ): BleProximityClient.StreamSendResult {
        if (activeSock != null && tcpOut != null) {
            val ok = runCatching {
                val plain = StreamChunkCodec.encode(pending.transferId, fileIndex, offset.toInt(), slice)
                tcpOut.write(CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, plain, key))
            }.isSuccess
            if (ok) return BleProximityClient.StreamSendResult.SENT
            onTcpDropped()
        }

        if (activeRfcomm != null && rfcommOut != null) {
            val ok = runCatching {
                val plain = StreamChunkCodec.encode(pending.transferId, fileIndex, offset.toInt(), slice)
                rfcommOut.write(CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, plain, key))
                rfcommOut.flush()
            }.isSuccess
            if (ok) return BleProximityClient.StreamSendResult.SENT
            onRfcommDropped()
        }

        if (slice.size <= BLE_CHUNK_BYTES) {
            return client.sendStreamChunk(pending.transferId, fileIndex, offset.toInt(), slice)
        }
        var off = 0
        while (off < slice.size) {
            val len = minOf(BLE_CHUNK_BYTES, slice.size - off)
            val part = slice.copyOfRange(off, off + len)
            val r = client.sendStreamChunk(pending.transferId, fileIndex, (offset + off).toInt(), part)
            if (r != BleProximityClient.StreamSendResult.SENT) return r
            off += len
        }
        return BleProximityClient.StreamSendResult.SENT
    }

    fun onTransferDecision(decision: TransferDecisionMessage) {
        pendingOutbound[decision.transferId]?.decisionDeferred?.complete(decision)
    }

    fun onTransferUpgrade(upgrade: TransferUpgradeMessage) {
        val outPending = pendingOutbound[upgrade.transferId]
        if (outPending != null) {
            synchronized(outPending.stateLock) {
                if (upgrade.tcpPort == -1 && !upgrade.ack) {
                    if (upgrade.ackedOffsets != null && upgrade.ackedOffsets.size == outPending.files.size) {
                        outPending.pendingDowngradeOffsets = upgrade.ackedOffsets
                    }
                } else if (upgrade.ack) {
                    val epoch = upgrade.upgradeEpoch
                    if (epoch != null && epoch < outPending.upgradeEpoch) return
                    if (epoch != null) outPending.upgradeEpoch = epoch
                    outPending.upgradeReady = true
                    outPending.lastAckAtMs = SystemClock.elapsedRealtime()
                    if (upgrade.ackedOffsets != null && upgrade.ackedOffsets.size == outPending.files.size) {
                        outPending.pendingRewindOffsets = upgrade.ackedOffsets
                    }
                }
            }
            outPending.wakeSignal.trySend(Unit)
            return
        }

        if (upgrade.ack || upgrade.tcpPort <= 0 || upgrade.lanIps.isEmpty()) return
        scope.launch {
            val session = inboundSessions[upgrade.transferId] ?: return@launch
            val canProbe = synchronized(session) {
                if (session.aborted || session.tcpSocket != null || session.probingUpgrade) false
                else { session.probingUpgrade = true; true }
            }
            if (!canProbe) return@launch
            val client = clientProvider() ?: run { synchronized(session) { session.probingUpgrade = false }; return@launch }
            val key = client.activeSessionKey() ?: run { synchronized(session) { session.probingUpgrade = false }; return@launch }
            val wifiNet = activeWifiNetwork()
            val localSnap = collectLocalIpSnapshot()
            val candidates = TransportNegotiation.rankTcpCandidates(
                peerLanIps = upgrade.lanIps,
                peerVpnIps = upgrade.vpnIps.orEmpty(),
                localLanIps = localSnap.lanIps,
                hasWifiNetwork = wifiNet != null
            )
            val result = raceVerifiedTcpConnect(candidates, wifiNet, upgrade.tcpPort, key, upgrade.transferId)
            if (result == null) {
                synchronized(session) { session.probingUpgrade = false }
                val apIsolated = TransportNegotiation.detectLikelyApIsolation(localSnap.lanIps, upgrade.lanIps, tcpSucceeded = false)
                if (apIsolated) {
                    publishLocalChannelTruth(
                        client,
                        ChannelTruth(ActiveChannel.BLE, true, TransportNegotiation.CHANNEL_ISOLATED, "蓝牙 · Wi-Fi隔离", TransportNegotiation.AP_ISOLATION_HINT),
                        sendPing = true
                    )
                }
                return@launch
            }
            val offsets = synchronized(session) {
                if (session.aborted || !inboundSessions.containsKey(session.offer.transferId)) {
                    runCatching { result.second.close() }
                    return@launch
                }
                session.tcpSocket = result.second
                session.transport = if (result.first.isLoopback) "USB 高速（已热切换）" else "Wi-Fi 高速（已热切换）"
                session.speedMeter.reset(SystemClock.elapsedRealtime(), session.receivedBytes)
                session.contiguousOffsetsLocked()
            }
            val upgradedTruth = if (result.first.isLoopback) {
                ChannelTruth(ActiveChannel.USB, false, TransportNegotiation.CHANNEL_USB, ActiveChannel.USB.badge, null)
            } else {
                ChannelTruth(ActiveChannel.WIFI, false, TransportNegotiation.CHANNEL_WIFI, ActiveChannel.WIFI.badge, null)
            }
            publishLocalChannelTruth(client, upgradedTruth, sendPing = true)
            val ackMsg = TransferUpgradeMessage(upgrade.transferId, upgrade.tcpPort, emptyList(), ack = true, ackedOffsets = offsets, upgradeEpoch = upgrade.upgradeEpoch)
            sendFrameOverInboundTcp(session, FrameType.TRANSFER_UPGRADE, ackMsg.toJsonBytes(), key)
            client.sendTransferUpgrade(ackMsg)
            Log.i(TAG, "接收端热切换成功 via=${session.transport} transfer=${upgrade.transferId} offsets=$offsets")
            receiveViaTcp(result.second, session, key)
        }
    }

    fun onStreamAck(ack: StreamAckMessage) {
        Log.i(TAG, "对端确认接收 transfer=${ack.transferId} file=${ack.fileIndex} ok=${ack.verified}")
        val pending = pendingOutbound[ack.transferId] ?: return
        pending.ackedFiles[ack.fileIndex] = ack
        pending.lastAckAtMs = SystemClock.elapsedRealtime()
        if (!ack.verified) {
            if (pending.failedError == null) pending.failedError = ack.error ?: "Mac 校验失败"
        } else if (pending.notifiedSentFiles.add(ack.fileIndex)) {
            val file = pending.files.firstOrNull { it.descriptor.fileIndex == ack.fileIndex }
            if (file != null) {
                onFileSent(file.descriptor.fileName, file.descriptor.mimeType, file.descriptor.sizeBytes, file.openUri, file.thumbUri)
            }
        }
        pending.wakeSignal.trySend(Unit)
    }

    fun cancelTransfer(transferId: String) {
        val client = clientProvider()
        pendingOutbound[transferId]?.let { pending ->
            pending.cancelled = true
            if (pending.failedError == null) pending.failedError = "已取消"
            runCatching { pending.serverSocket?.close() }
            runCatching { pending.upgradedSocket?.close() }
            runCatching { pending.rfcommSocket?.close() }
            client?.purgeStreamChunks(transferId)
            client?.sendTransferCancel(TransferCancelMessage(transferId, "发送端已取消"))
            pending.decisionDeferred.complete(TransferDecisionMessage(transferId, false, "已取消"))
            pending.wakeSignal.trySend(Unit)
            return
        }
        inboundSessions[transferId]?.let { session ->
            client?.sendTransferCancel(TransferCancelMessage(transferId, "接收端已取消"))
            abortInboundSession(session, "已取消")
        }
    }

    fun onTransferCancel(cancel: TransferCancelMessage) {
        val reason = cancel.reason ?: "对端已取消"
        pendingOutbound[cancel.transferId]?.let { pending ->
            pending.cancelled = true
            if (pending.failedError == null) pending.failedError = reason
            runCatching { pending.serverSocket?.close() }
            runCatching { pending.upgradedSocket?.close() }
            runCatching { pending.rfcommSocket?.close() }
            clientProvider()?.purgeStreamChunks(cancel.transferId)
            pending.decisionDeferred.complete(TransferDecisionMessage(cancel.transferId, false, reason))
            pending.wakeSignal.trySend(Unit)
            return
        }
        inboundSessions[cancel.transferId]?.let { session ->
            abortInboundSession(session, reason)
        }
    }

    fun onTransferOffer(offer: TransferOfferMessage) {
        scope.launch {
            val client = clientProvider() ?: return@launch
            val key = client.activeSessionKey() ?: return@launch
            if (offer.kind == "clipboard_image" && !syncMacClipImagesProvider()) {
                client.sendTransferDecision(TransferDecisionMessage(offer.transferId, false, "skipped_clip_image"))
                return@launch
            }
            if (offer.files.isEmpty() || offer.files.any { it.sizeBytes < 0L || it.sizeBytes > NXLinkProtocol.MAX_SINGLE_FILE_BYTES }) {
                client.sendTransferDecision(TransferDecisionMessage(offer.transferId, false, "单文件超过 4GB 协议上限"))
                return@launch
            }
            acquireTransferLocks()
            client.requestHighSpeedLink(true)
            val tempDir = File(context.cacheDir, "airdrop_in/${offer.transferId}").apply { mkdirs() }

            val wifiNet = activeWifiNetwork()
            val localSnap = collectLocalIpSnapshot()
            val candidates = TransportNegotiation.rankTcpCandidates(
                peerLanIps = offer.lanIps,
                peerVpnIps = offer.vpnIps,
                localLanIps = localSnap.lanIps,
                hasWifiNetwork = wifiNet != null
            )

            val knownIsoOnlyLan = lastObservedApIsolation && candidates.none { it.isLoopback || it.isVpn }
            val tcpResult = if (offer.tcpPort > 0 && candidates.isNotEmpty()) {
                raceVerifiedTcpConnect(
                    candidates,
                    wifiNet,
                    offer.tcpPort,
                    key,
                    offer.transferId,
                    overallTimeoutMs = if (knownIsoOnlyLan) 450L else TCP_RACE_TIMEOUT_MS
                )
            } else null

            val inboundTruth = TransportNegotiation.evaluateLocalProbe(
                reachedCandidate = tcpResult?.first,
                localLanIps = localSnap.lanIps,
                peerLanIps = offer.lanIps,
                hasLocalWifi = wifiNet != null,
                probedTcp = offer.tcpPort > 0
            )

            val rfcommSock = if (tcpResult == null) {
                val addr = offer.btClassicAddr ?: client.peerBtClassicAddr
                val ch = offer.rfcommChannel ?: client.peerRfcommChannel
                if (!addr.isNullOrEmpty() && ch > 0) {
                    connectVerifiedRfcomm(addr, ch, key, offer.transferId)
                } else null
            } else null

            val transport = when {
                tcpResult != null && tcpResult.first.isLoopback -> "USB 高速"
                tcpResult != null -> "Wi-Fi 高速"
                rfcommSock != null -> "蓝牙"
                else -> "蓝牙"
            }
            publishLocalChannelTruth(client, inboundTruth, sendPing = true)
            val session = InboundSession(offer, transport, tempDir)
            session.tcpSocket = tcpResult?.second
            session.rfcommSocket = rfcommSock
            inboundSessions[offer.transferId] = session

            val reason = when {
                tcpResult != null -> "tcp"
                rfcommSock != null -> "rfcomm"
                else -> "ble"
            }
            client.sendTransferDecision(TransferDecisionMessage(offer.transferId, true, reason))
            val title = offer.files.firstOrNull()?.fileName ?: "接收文件"
            onInboundProgress(TransferProgress(offer.transferId, title, "正在接收", transport, 0.02f, batchLabel = batchTag(0, offer.files.size)))

            if (tcpResult != null) receiveViaTcp(tcpResult.second, session, key)
            else if (rfcommSock != null) receiveViaRfcomm(rfcommSock, session, key)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectVerifiedRfcomm(
        macAddr: String,
        channel: Int,
        sessionKey: ByteArray,
        transferId: String
    ): BluetoothSocket? = withContext(Dispatchers.IO) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return@withContext null
        if (!adapter.isEnabled) return@withContext null
        val device = runCatching { adapter.getRemoteDevice(macAddr) }.getOrNull() ?: return@withContext null
        val probe = expectedTcpProbe(sessionKey, transferId)

        var currentSock: BluetoothSocket? = null
        try {
            runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }
            val attempts = listOf(
                { device.createInsecureRfcommSocketToServiceRecord(NXLinkProtocol.RFCOMM_UUID) },
                {
                    val m = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
                    m.invoke(device, channel) as BluetoothSocket
                }
            )
            for (factory in attempts) {
                val sock = runCatching { factory() }.getOrNull() ?: continue
                currentSock = sock
                val watchdog = scope.launch(Dispatchers.IO) {
                    delay(2_200L)
                    runCatching { sock.close() }
                }
                val verified = try {
                    sock.connect()
                    val out = sock.outputStream
                    out.write(probe)
                    out.flush()
                    val reply = ByteArray(TCP_PROBE_LEN)
                    if (readExact(sock.inputStream, reply) == TCP_PROBE_LEN && CryptoEngine.constantTimeEquals(probe, reply)) {
                        sock
                    } else {
                        runCatching { sock.close() }
                        null
                    }
                } catch (_: Exception) {
                    runCatching { sock.close() }
                    null
                } finally {
                    watchdog.cancel()
                }
                if (verified != null) {
                    currentSock = null
                    Log.i(TAG, "经典蓝牙 RFCOMM 连接成功 addr=$macAddr ch=$channel transfer=$transferId")
                    return@withContext verified
                }
                currentSock = null
            }
            Log.w(TAG, "经典蓝牙 RFCOMM 建连未通过，快速降级 BLE transfer=$transferId")
            null
        } finally {
            currentSock?.let { runCatching { it.close() } }
            currentSock = null
        }
    }

    private suspend fun receiveViaRfcomm(sock: BluetoothSocket, session: InboundSession, key: ByteArray) = withContext(Dispatchers.IO) {
        val pauseClient = clientProvider()
        pauseClient?.beginRfcommTransfer()
        val decoder = FrameDecoder(300_008)
        val buf = ByteArray(RFCOMM_BUFFER_BYTES)
        try {
            val input = BufferedInputStream(sock.inputStream, RFCOMM_BUFFER_BYTES)
            while (inboundSessions.containsKey(session.offer.transferId) && !session.aborted) {
                val r = input.read(buf)
                if (r < 0) break
                if (r == 0) continue
                for (frame in decoder.append(buf, 0, r)) {
                    val plain = runCatching { CryptoEngine.open(frame.payload, key) }.getOrNull() ?: continue
                    when (frame.type) {
                        FrameType.STREAM_CHUNK -> handleInboundChunk(StreamChunkCodec.decode(plain))
                        FrameType.TRANSFER_CANCEL -> onTransferCancel(TransferCancelMessage.parse(plain))
                        else -> Unit
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RFCOMM receive ended: ${e.message}")
        } finally {
            pauseClient?.endRfcommTransfer()
            synchronized(session) {
                if (session.rfcommSocket === sock) session.rfcommSocket = null
            }
            runCatching { sock.close() }
        }
    }

    private suspend fun raceVerifiedTcpConnect(
        candidates: List<TcpProbeCandidate>,
        wifiNetwork: Network?,
        port: Int,
        sessionKey: ByteArray,
        transferId: String,
        overallTimeoutMs: Long = TCP_RACE_TIMEOUT_MS
    ): Pair<TcpProbeCandidate, Socket>? = withContext(Dispatchers.IO) {
        val probe = expectedTcpProbe(sessionKey, transferId)
        TransportNegotiation.raceCandidates(
            candidates = candidates,
            overallTimeoutMs = overallTimeoutMs,
            loopbackHeadStartMs = 60L,
            probe = { candidate ->
                val net = if (candidate.preferWifiNetwork) wifiNetwork else null
                connectAndVerifyTcp(candidate.ip, port, net, probe)
                    ?: if (net != null && !candidate.isLoopback) connectAndVerifyTcp(candidate.ip, port, null, probe) else null
            },
            cleanup = { sock -> runCatching { sock.close() } }
        )
    }

    private suspend fun connectAndVerifyTcp(
        ip: String,
        port: Int,
        network: Network?,
        probe: ByteArray
    ): Socket? {
        val sock = Socket()
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) runCatching { sock.close() }
        }
        return try {
            network?.bindSocket(sock)
            sock.tcpNoDelay = true
            sock.receiveBufferSize = 512 * 1024
            sock.connect(InetSocketAddress(ip, port), TCP_CONNECT_TIMEOUT_MS)
            sock.soTimeout = TCP_PROBE_TIMEOUT_MS
            sock.getOutputStream().write(probe)
            sock.getOutputStream().flush()
            val reply = ByteArray(TCP_PROBE_LEN)
            if (readExact(sock.getInputStream(), reply) == TCP_PROBE_LEN && CryptoEngine.constantTimeEquals(probe, reply)) {
                sock.soTimeout = 0
                cancelHandle?.dispose()
                sock
            } else {
                cancelHandle?.dispose()
                runCatching { sock.close() }
                null
            }
        } catch (_: Exception) {
            cancelHandle?.dispose()
            runCatching { sock.close() }
            null
        }
    }

    private suspend fun sendFrameOverInboundTcp(session: InboundSession, type: FrameType, plaintext: ByteArray, key: ByteArray) {
        val sock = session.tcpSocket ?: return
        val sealed = runCatching { CryptoEngine.sealFrame(type, plaintext, key) }.getOrNull() ?: return
        session.tcpWriteMutex.withLock {
            runCatching {
                val out = sock.getOutputStream()
                out.write(sealed)
                out.flush()
            }
        }
    }

    private suspend fun receiveViaTcp(sock: Socket, session: InboundSession, key: ByteArray) = withContext(Dispatchers.IO) {
        val decoder = FrameDecoder(300_008)
        val buf = ByteArray(262_144)
        var readError: Exception? = null
        try {
            val input = sock.getInputStream()
            while (inboundSessions.containsKey(session.offer.transferId) && !session.aborted) {
                val r = input.read(buf)
                if (r < 0) break
                if (r == 0) continue
                for (frame in decoder.append(buf, 0, r)) {
                    if (frame.type == FrameType.STREAM_CHUNK) {
                        handleInboundChunk(StreamChunkCodec.decode(CryptoEngine.open(frame.payload, key)))
                    }
                }
            }
        } catch (e: Exception) {
            readError = e
        }

        val shouldDowngrade = synchronized(session) {
            if (session.aborted || !inboundSessions.containsKey(session.offer.transferId)) false
            else if (session.tcpSocket !== sock) false
            else readError != null || decoder.bufferedBytes > 0 || !session.allFilesReachedSizeLocked()
        }
        if (shouldDowngrade) {
            val offsets = synchronized(session) {
                if (session.tcpSocket === sock) session.tcpSocket = null
                session.probingUpgrade = false
                session.transport = "蓝牙直连（已降级续传）"
                session.speedMeter.reset(SystemClock.elapsedRealtime(), session.receivedBytes)
                session.contiguousOffsetsLocked()
            }
            runCatching { sock.close() }
            Log.w(TAG, "TCP receive interrupted, sending BLE downgrade offsets=$offsets err=${readError?.message}")
            clientProvider()?.sendTransferUpgrade(TransferUpgradeMessage(session.offer.transferId, -1, emptyList(), ack = false, ackedOffsets = offsets))
        }
    }

    fun onStreamChunk(slice: StreamChunkSlice) {
        inboundChunkQueue.trySend(slice)
    }

    private suspend fun handleInboundChunk(slice: StreamChunkSlice) {
        val session = inboundSessions[slice.transferId] ?: return
        val desc = session.offer.files.firstOrNull { it.fileIndex == slice.fileIndex } ?: return
        val offset = slice.chunkIndex.toLong() and 0xFFFFFFFFL
        val length = slice.bytes.size.toLong()

        var shouldFinalize = false
        var tmpFileToVerify: File? = null
        var progressSnapshot = 0f
        var completedCountSnapshot = 0
        var receivedBytesSnapshot = 0L

        synchronized(session) {
            if (session.aborted) return
            if (session.finalizedFiles.contains(slice.fileIndex)) return
            if (session.fileStates[slice.fileIndex] != InboundFileState.WRITING) return

            val ivSet = session.intervals[slice.fileIndex] ?: return
            val rec = ivSet.record(offset, length) ?: return
            session.lastActivityMs = SystemClock.elapsedRealtime()

            val raf = session.fileOutputs.getOrPut(slice.fileIndex) {
                val safeName = NXLinkProtocol.sanitizeFileName(desc.fileName, slice.fileIndex)
                val tmp = File(session.tempDir, "${slice.fileIndex}_$safeName")
                session.fileTemps[slice.fileIndex] = tmp
                RandomAccessFile(tmp, "rw").apply { if (desc.sizeBytes > 0L) setLength(desc.sizeBytes) }
            }
            if (rec.addedBytes > 0L) {
                raf.seek(offset)
                raf.write(slice.bytes)
                session.receivedBytes += rec.addedBytes
            }
            receivedBytesSnapshot = session.receivedBytes
            progressSnapshot = (session.receivedBytes.toFloat() / session.totalBytes).coerceIn(0.02f, 0.99f)
            completedCountSnapshot = session.completedFiles

            if (ivSet.isComplete) {
                session.fileStates[slice.fileIndex] = InboundFileState.VERIFYING
                session.fileOutputs.remove(slice.fileIndex)?.let { runCatching { it.close() } }
                session.inFlightFinalizations += 1
                tmpFileToVerify = session.fileTemps[slice.fileIndex]
                shouldFinalize = true
            }
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - session.lastProgressEmitMs >= 280L || shouldFinalize) {
            session.lastProgressEmitMs = nowMs
            val speed = synchronized(session) { formatSpeed(session.speedMeter.sample(nowMs, receivedBytesSnapshot)) }
            onInboundProgress(TransferProgress(session.offer.transferId, desc.fileName, "正在接收", session.transport, progressSnapshot, speed, batchTag(completedCountSnapshot, session.offer.files.size)))
        }

        if (shouldFinalize && tmpFileToVerify != null) {
            val tmpFile = tmpFileToVerify!!
            scope.launch(Dispatchers.IO) {
                val shaOk = runCatching { sha256File(tmpFile).equals(desc.sha256Hex, ignoreCase = true) }.getOrDefault(false)
                val savedUri = if (shaOk) saveToMediaStore(tmpFile, NXLinkProtocol.sanitizeFileName(desc.fileName, slice.fileIndex), desc.mimeType) else null
                val finalOk = shaOk && savedUri != null
                if (!finalOk) runCatching { tmpFile.delete() }

                val client = clientProvider()
                val key = client?.activeSessionKey()
                val ackMsg = StreamAckMessage(
                    session.offer.transferId,
                    desc.fileIndex,
                    finalOk,
                    if (finalOk) null else (if (shaOk) "保存到相册/下载目录失败" else "SHA-256 校验失败")
                )
                if (key != null) {
                    sendFrameOverInboundTcp(session, FrameType.STREAM_ACK, ackMsg.toJsonBytes(), key)
                }
                client?.sendStreamAck(ackMsg)

                var batchCompleted = false
                synchronized(session) {
                    session.inFlightFinalizations -= 1
                    if (!session.aborted) {
                        if (finalOk) {
                            session.fileStates[slice.fileIndex] = InboundFileState.FINALIZED
                            session.finalizedFiles.add(slice.fileIndex)
                            session.completedFiles += 1
                            batchCompleted = session.allFilesFinalizedLocked() && session.inFlightFinalizations == 0
                        }
                    }
                }

                if (!finalOk) {
                    abortInboundSession(session, ackMsg.error ?: "SHA-256 校验失败")
                    return@launch
                }

                onFileReceived(desc.fileName, desc.mimeType, desc.sizeBytes, savedUri, session.offer.kind == "clipboard_image")

                if (batchCompleted) {
                    val doneSec = ((SystemClock.elapsedRealtime() - session.startedAtMs).coerceAtLeast(50L)) / 1000.0
                    val doneSpeed = formatSpeed(session.totalBytes / doneSec)
                    Log.i(TAG, "接收并校验完成 count=${session.offer.files.size} bytes=${session.totalBytes} speed=$doneSpeed via=${session.transport}")
                    onInboundProgress(TransferProgress(session.offer.transferId, desc.fileName, "已接收", session.transport, 1f, doneSpeed, batchTag(session.offer.files.size, session.offer.files.size), completed = true))
                    cleanupInbound(session.offer.transferId, delayCloseTcp = true)
                }
            }
        }
    }

    private fun abortInboundSession(session: InboundSession, error: String) {
        val firstAbort = synchronized(session) {
            if (session.aborted) false else { session.aborted = true; true }
        }
        if (!firstAbort) return
        onInboundProgress(TransferProgress(session.offer.transferId, session.offer.files.firstOrNull()?.fileName ?: "接收文件", "接收失败", error, 0f, error = error))
        cleanupInbound(session.offer.transferId, delayCloseTcp = false)
    }

    private fun cleanupInbound(transferId: String, delayCloseTcp: Boolean) {
        val session = inboundSessions.remove(transferId) ?: return
        val sockToClose: Socket?
        val rfToClose: BluetoothSocket?
        synchronized(session) {
            session.fileOutputs.values.forEach { runCatching { it.close() } }
            session.fileOutputs.clear()
            sockToClose = session.tcpSocket
            session.tcpSocket = null
            rfToClose = session.rfcommSocket
            session.rfcommSocket = null
        }
        runCatching { session.tempDir.deleteRecursively() }
        if (rfToClose != null) runCatching { rfToClose.close() }
        if (sockToClose != null) {
            if (delayCloseTcp) {
                scope.launch {
                    delay(350L)
                    runCatching { sockToClose.close() }
                }
            } else {
                runCatching { sockToClose.close() }
            }
        }
        releaseTransferLocks()
    }

    private fun generateSentThumbnail(file: File, mime: String, transferId: String, fileIdx: Int): Uri? {
        val isImage = mime.startsWith("image/", ignoreCase = true)
        val isVideo = mime.startsWith("video/", ignoreCase = true)
        if (!isImage && !isVideo) return null
        return runCatching {
            val bmp: Bitmap? = if (isImage) {
                val src = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    val w = info.size.width.coerceAtLeast(1)
                    val h = info.size.height.coerceAtLeast(1)
                    val scale = maxOf(w, h).toFloat() / 96f
                    val tw = (w / scale).toInt().coerceAtLeast(1)
                    val th = (h / scale).toInt().coerceAtLeast(1)
                    decoder.setTargetSize(tw, th)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            } else {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    mmr.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 96, 96)
                } finally {
                    runCatching { mmr.release() }
                }
            }
            if (bmp == null) return@runCatching null
            val dir = File(context.cacheDir, "sent_thumbs").apply { mkdirs() }
            val outFile = File(dir, "${transferId}_${fileIdx}.jpg")
            FileOutputStream(outFile).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
            bmp.recycle()
            Uri.fromFile(outFile)
        }.getOrNull()
    }

    private fun pruneSentThumbnails() {
        runCatching {
            val dir = File(context.cacheDir, "sent_thumbs")
            val files = dir.listFiles() ?: return
            if (files.size <= MAX_SENT_THUMBS) return
            files.sortedByDescending { it.lastModified() }.drop(MAX_SENT_THUMBS).forEach { it.delete() }
        }
    }

    private fun readExact(input: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val r = input.read(dest, total, dest.size - total)
            if (r <= 0) break
            total += r
        }
        return total
    }

    private fun activeWifiNetwork(): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun collectLocalIps(): Pair<List<String>, List<String>> {
        val snap = collectLocalIpSnapshot()
        return snap.lanIps to snap.vpnIps
    }

    private fun saveToMediaStore(source: File, fileName: String, mimeType: String): Uri? {
        val isImage = mimeType.startsWith("image/", ignoreCase = true)
        val isVideo = mimeType.startsWith("video/", ignoreCase = true)
        val collection = when {
            isImage -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = if (isImage || isVideo) "${Environment.DIRECTORY_DCIM}/Laink" else "${Environment.DIRECTORY_DOWNLOADS}/Laink"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                BufferedInputStream(FileInputStream(source), 65_536).use { input ->
                    input.copyTo(out, 65_536)
                }
            }
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }; null
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, String> {
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            val name = f.name.ifBlank { "file_${System.currentTimeMillis()}" }
            val clean = name.replaceFirst(Regex("^\\d+_"), "").ifBlank { name }
            return clean to guessMime(clean)
        }
        var name = "file_${System.currentTimeMillis()}"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { name = it }
            }
        }
        return name to (context.contentResolver.getType(uri) ?: guessMime(name))
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"; "heic" -> "image/heic"
        "mp4" -> "video/mp4"; "mov" -> "video/quicktime"; "mp3" -> "audio/mpeg"; "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"; "zip" -> "application/zip"; "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    private fun sha256File(file: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(65_536)
            while (true) { val r = input.read(buf); if (r <= 0) break; d.update(buf, 0, r) }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun batchTag(done: Int, total: Int): String {
        val q = queuedBatches.get()
        val base = if (total > 1) "$done/$total" else ""
        return when {
            q > 0 && base.isNotEmpty() -> "$base · 队列+$q"
            q > 0 -> "队列+$q"
            else -> base
        }
    }
}
