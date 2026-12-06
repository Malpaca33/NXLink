package com.nxlink.app.transfer

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
    private val onOutboundProgress: (TransferProgress?) -> Unit,
    private val onInboundProgress: (TransferProgress?) -> Unit,
    private val onFileReceived: (String, String, Long, Uri?, Boolean) -> Unit,
    private val onFileSent: (String, Int, Uri?) -> Unit
) {
    companion object {
        private const val TAG = "NXLinkAirDrop"
        private const val BLE_CHUNK_BYTES = 32_768
        private const val TCP_CHUNK_BYTES = 245_760
        private const val TCP_CONNECT_TIMEOUT_MS = 500
        private const val TCP_PROBE_TIMEOUT_MS = 450
        private const val TCP_PROBE_LEN = 16
        private const val DECISION_TIMEOUT_MS = 15_000L
        private const val MAX_BLE_TOTAL_BYTES = 50L * 1024 * 1024

        fun formatSpeed(bytesPerSec: Double): String = when {
            bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024 * 1024))
            bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024)
            bytesPerSec > 0 -> String.format("%.0f B/s", bytesPerSec)
            else -> ""
        }

        fun isTailscaleIpv4(ip: String): Boolean {
            val parts = ip.split(".")
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return a == 100 && b in 64..127
        }

        fun expectedTcpProbe(sessionKey: ByteArray, transferId: String): ByteArray =
            CryptoEngine.authHmac(sessionKey, "TCP:$transferId").copyOf(TCP_PROBE_LEN)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class OutboundFile(val descriptor: TransferFileDescriptor, val localFile: File)

    private class PendingOutbound(
        val transferId: String,
        val files: List<OutboundFile>,
        val serverSocket: ServerSocket?,
        val decisionDeferred: CompletableDeferred<TransferDecisionMessage> = CompletableDeferred(),
        val initialSocketDeferred: CompletableDeferred<Socket?> = CompletableDeferred()
    ) {
        @Volatile var upgradedSocket: Socket? = null
        @Volatile var upgradeReady: Boolean = false
        var acceptJob: Job? = null
    }

    private class InboundSession(
        val offer: TransferOfferMessage,
        @Volatile var transport: String,
        val tempDir: File,
        val startedAtMs: Long = SystemClock.elapsedRealtime()
    ) {
        val totalBytes: Long = offer.files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var receivedBytes: Long = 0L
        var completedFiles: Int = 0
        var lastProgressEmitMs: Long = 0L
        val fileOutputs = HashMap<Int, BufferedOutputStream>()
        val fileWritten = HashMap<Int, Long>()
        val fileTemps = HashMap<Int, File>()
        val seenChunks = HashSet<Long>()
    }

    private val pendingOutbound = ConcurrentHashMap<String, PendingOutbound>()
    private val inboundSessions = ConcurrentHashMap<String, InboundSession>()
    private val inboundChunkQueue = Channel<StreamChunkSlice>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (slice in inboundChunkQueue) {
                runCatching { handleInboundChunk(slice) }
                    .onFailure { Log.w(TAG, "inbound chunk error: ${it.message}") }
            }
        }
    }

    fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val client = clientProvider()
            if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
                onOutboundProgress(TransferProgress("err", "请先连接到 Mac", "正在发送", "未连接", 0f, error = "当前未连接到 Mac"))
                return@launch
            }
            val key = client.activeSessionKey() ?: return@launch
            client.requestHighSpeedLink(true)
            val transferId = UUID.randomUUID().toString().lowercase()
            val stagingDir = File(context.cacheDir, "airdrop_out/$transferId").apply { mkdirs() }
            val stagedFiles = ArrayList<OutboundFile>()
            var firstImageUri: Uri? = null

            try {
                onOutboundProgress(TransferProgress(transferId, "正在准备 ${uris.size} 个项目…", "正在发送", "准备中", 0.02f))
                uris.forEachIndexed { idx, uri ->
                    val (name, mime) = queryMeta(uri)
                    if (firstImageUri == null && mime.startsWith("image/") && uri.scheme == "content") firstImageUri = uri
                    val dest = File(stagingDir, "${idx}_$name")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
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
                    } ?: return@forEachIndexed
                    if (uri.scheme == "file" && uri.path?.contains("/share_stage/") == true) runCatching { File(uri.path!!).delete() }
                    stagedFiles.add(OutboundFile(TransferFileDescriptor(idx, name, mime, size, digest.digest().joinToString("") { "%02x".format(it) }), dest))
                }
                if (stagedFiles.isEmpty()) { onOutboundProgress(null); return@launch }

                val thumbPath = stagedFiles.firstOrNull { it.descriptor.mimeType.startsWith("image/") }?.localFile?.absolutePath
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
                                if (!pending.initialSocketDeferred.complete(verified)) {
                                    pending.upgradedSocket?.let { runCatching { it.close() } }
                                    pending.upgradedSocket = verified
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
                onOutboundProgress(TransferProgress(transferId, displayTitle, "正在发送", "协商中", 0.04f, batchLabel = batchTag(0, stagedFiles.size), thumbnailPath = thumbPath))

                if (!client.sendTransferOffer(offer)) throw IllegalStateException("发送传输请求失败")
                val decision = withTimeoutOrNull(DECISION_TIMEOUT_MS) { pending.decisionDeferred.await() }
                    ?: throw IllegalStateException("Mac 响应超时")
                if (!decision.accepted) throw IllegalStateException(decision.reason ?: "对方已拒绝")

                val initialSock = if (decision.reason == "tcp") {
                    withTimeoutOrNull(1_500L) { pending.initialSocketDeferred.await() }
                } else {
                    pending.initialSocketDeferred.complete(null)
                    null
                }

                val startedAt = SystemClock.elapsedRealtime()
                val totalBytes = stagedFiles.sumOf { it.descriptor.sizeBytes }.coerceAtLeast(1L)
                val finalLabel = streamOutbound(client, key, pending, initialSock, displayTitle, thumbPath, startedAt, totalBytes)

                val elapsedSec = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(50L)) / 1000.0
                val avgSpeed = formatSpeed(totalBytes / elapsedSec)
                Log.i(TAG, "发送完成 count=${stagedFiles.size} bytes=$totalBytes speed=$avgSpeed via=$finalLabel")

                onFileSent(displayTitle, stagedFiles.size, firstImageUri)
                onOutboundProgress(TransferProgress(transferId, displayTitle, "已发送", finalLabel, 1f, avgSpeed, batchTag(stagedFiles.size, stagedFiles.size), thumbPath, completed = true))
            } catch (e: Exception) {
                Log.w(TAG, "sendUris failed: ${e.message}")
                onOutboundProgress(TransferProgress(transferId, "传输未完成", "正在发送", "失败", 0f, error = e.message ?: "发送失败"))
            } finally {
                pendingOutbound.remove(transferId)?.let { p ->
                    p.acceptJob?.cancel()
                    p.serverSocket?.let { runCatching { it.close() } }
                    p.upgradedSocket?.let { runCatching { it.close() } }
                }
                runCatching { stagingDir.deleteRecursively() }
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
            s.soTimeout = 15_000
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
        displayTitle: String,
        thumbPath: String?,
        startedAt: Long,
        totalBytes: Long
    ): String = withContext(Dispatchers.IO) {
        var activeSock: Socket? = initialSock
        var tcpOut: BufferedOutputStream? = activeSock?.let { BufferedOutputStream(it.getOutputStream(), 256 * 1024) }
        var transportLabel = if (activeSock != null) "高速通道" else "蓝牙直连"
        if (activeSock == null && totalBytes > MAX_BLE_TOTAL_BYTES) {
            throw IllegalStateException("文件超过 50MB，请插 USB 或连 Wi-Fi")
        }

        val tcpBuf = ByteArray(TCP_CHUNK_BYTES)
        val bleBuf = ByteArray(BLE_CHUNK_BYTES)
        var sent = 0L
        var lastEmit = 0L

        try {
            pending.files.forEachIndexed { idx, item ->
                var chunkIndex = 0
                BufferedInputStream(FileInputStream(item.localFile), 256 * 1024).use { input ->
                    while (true) {
                        if (activeSock == null && pending.upgradeReady && pending.upgradedSocket != null) {
                            activeSock = pending.upgradedSocket
                            pending.upgradedSocket = null
                            tcpOut = runCatching { BufferedOutputStream(activeSock!!.getOutputStream(), 256 * 1024) }.getOrNull()
                            if (tcpOut != null) {
                                transportLabel = "USB 高速（已热切换）"
                                Log.i(TAG, "传输中热切换至 USB 高速 transfer=${pending.transferId}")
                            }
                        }

                        val buf = if (tcpOut != null) tcpBuf else bleBuf
                        val r = input.read(buf)
                        if (r <= 0) break
                        val slice = if (r == buf.size) buf else buf.copyOf(r)
                        val curChunk = chunkIndex++

                        var sentOverTcp = false
                        val out = tcpOut
                        if (out != null) {
                            val ok = runCatching {
                                val plain = StreamChunkCodec.encode(pending.transferId, item.descriptor.fileIndex, curChunk, slice)
                                out.write(CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, plain, key))
                            }.isSuccess
                            if (ok) {
                                sentOverTcp = true
                            } else {
                                runCatching { activeSock?.close() }
                                activeSock = null
                                tcpOut = null
                                transportLabel = "蓝牙直连（已降级续传）"
                                Log.w(TAG, "高速通道中断，无缝降级蓝牙续传 transfer=${pending.transferId}")
                            }
                        }

                        if (!sentOverTcp) {
                            if (slice.size <= BLE_CHUNK_BYTES) {
                                if (!client.sendStreamChunk(pending.transferId, item.descriptor.fileIndex, curChunk, slice)) {
                                    throw IllegalStateException("蓝牙链路中断")
                                }
                            } else {
                                var off = 0
                                var sub = 0
                                while (off < slice.size) {
                                    val len = minOf(BLE_CHUNK_BYTES, slice.size - off)
                                    val part = slice.copyOfRange(off, off + len)
                                    if (!client.sendStreamChunk(pending.transferId, item.descriptor.fileIndex, curChunk * 10 + sub++, part)) {
                                        throw IllegalStateException("蓝牙链路中断")
                                    }
                                    off += len
                                }
                            }
                        }

                        sent += r
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastEmit >= 110L || sent >= totalBytes) {
                            lastEmit = now
                            val sec = ((now - startedAt).coerceAtLeast(50L)) / 1000.0
                            onOutboundProgress(TransferProgress(pending.transferId, displayTitle, "正在发送", transportLabel, (sent.toFloat() / totalBytes).coerceIn(0.05f, 0.99f), formatSpeed(sent / sec), batchTag(idx + 1, pending.files.size), thumbPath))
                        }
                    }
                }
            }
            runCatching { tcpOut?.flush() }
        } finally {
            runCatching { activeSock?.close() }
        }
        transportLabel
    }

    fun onTransferDecision(decision: TransferDecisionMessage) {
        pendingOutbound[decision.transferId]?.decisionDeferred?.complete(decision)
    }

    fun onTransferUpgrade(upgrade: TransferUpgradeMessage) {
        if (upgrade.ack) {
            pendingOutbound[upgrade.transferId]?.let { it.upgradeReady = true }
            return
        }
        scope.launch {
            val session = inboundSessions[upgrade.transferId] ?: return@launch
            val client = clientProvider() ?: return@launch
            val key = client.activeSessionKey() ?: return@launch
            if (upgrade.tcpPort <= 0 || upgrade.lanIps.isEmpty()) return@launch
            val candidates = upgrade.lanIps.map { it to (if (it == "127.0.0.1") null else activeWifiNetwork()) }
            val result = raceVerifiedTcpConnect(candidates, upgrade.tcpPort, key, upgrade.transferId) ?: return@launch
            session.transport = if (result.first == "127.0.0.1") "USB 高速（已热切换）" else "Wi-Fi 高速（已热切换）"
            client.sendTransferUpgrade(TransferUpgradeMessage(upgrade.transferId, upgrade.tcpPort, emptyList(), ack = true))
            Log.i(TAG, "接收端热切换成功 via=${session.transport} transfer=${upgrade.transferId}")
            receiveViaTcp(result.second, session, key)
        }
    }

    fun onStreamAck(ack: StreamAckMessage) {
        Log.i(TAG, "对端确认接收 transfer=${ack.transferId} file=${ack.fileIndex} ok=${ack.verified}")
    }

    fun onTransferOffer(offer: TransferOfferMessage) {
        scope.launch {
            val client = clientProvider() ?: return@launch
            val key = client.activeSessionKey() ?: return@launch
            client.requestHighSpeedLink(true)
            val tempDir = File(context.cacheDir, "airdrop_in/${offer.transferId}").apply { mkdirs() }

            val wifiNet = activeWifiNetwork()
            val candidates = ArrayList<Pair<String, Network?>>()
            if (offer.lanIps.contains("127.0.0.1")) candidates.add("127.0.0.1" to null)
            if (wifiNet != null) offer.lanIps.filter { it != "127.0.0.1" }.forEach { candidates.add(it to wifiNet) }
            offer.vpnIps.filter { isTailscaleIpv4(it) }.forEach { candidates.add(it to null) }

            val tcpResult = if (offer.tcpPort > 0 && candidates.isNotEmpty()) {
                raceVerifiedTcpConnect(candidates, offer.tcpPort, key, offer.transferId)
            } else null

            val transport = when {
                tcpResult == null -> "蓝牙直连"
                tcpResult.first == "127.0.0.1" -> "USB 高速"
                else -> "Wi-Fi 高速"
            }
            val session = InboundSession(offer, transport, tempDir)
            inboundSessions[offer.transferId] = session

            client.sendTransferDecision(TransferDecisionMessage(offer.transferId, true, if (tcpResult != null) "tcp" else "ble"))
            val title = offer.files.firstOrNull()?.fileName ?: "接收文件"
            onInboundProgress(TransferProgress(offer.transferId, title, "正在接收", transport, 0.02f, batchLabel = batchTag(0, offer.files.size)))

            if (tcpResult != null) receiveViaTcp(tcpResult.second, session, key)
        }
    }

    private suspend fun raceVerifiedTcpConnect(
        candidates: List<Pair<String, Network?>>,
        port: Int,
        sessionKey: ByteArray,
        transferId: String
    ): Pair<String, Socket>? = withContext(Dispatchers.IO) {
        val probe = expectedTcpProbe(sessionKey, transferId)
        val winner = CompletableDeferred<Pair<String, Socket>?>()
        val remaining = AtomicInteger(candidates.size)

        val jobs = candidates.map { (ip, net) ->
            async {
                val verifiedSock = runCatching {
                    val sock = Socket()
                    net?.bindSocket(sock)
                    sock.tcpNoDelay = true
                    sock.receiveBufferSize = 512 * 1024
                    sock.connect(InetSocketAddress(ip, port), TCP_CONNECT_TIMEOUT_MS)
                    sock.soTimeout = TCP_PROBE_TIMEOUT_MS
                    sock.getOutputStream().write(probe)
                    sock.getOutputStream().flush()
                    val reply = ByteArray(TCP_PROBE_LEN)
                    if (readExact(sock.getInputStream(), reply) == TCP_PROBE_LEN && CryptoEngine.constantTimeEquals(probe, reply)) {
                        sock.soTimeout = 15_000
                        sock
                    } else {
                        runCatching { sock.close() }; null
                    }
                }.getOrNull()

                if (verifiedSock != null) {
                    if (!winner.complete(ip to verifiedSock)) runCatching { verifiedSock.close() }
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val result = withTimeoutOrNull((TCP_CONNECT_TIMEOUT_MS + TCP_PROBE_TIMEOUT_MS + 150).toLong()) { winner.await() }
        jobs.forEach { it.cancel() }
        result
    }

    private suspend fun receiveViaTcp(sock: Socket, session: InboundSession, key: ByteArray) = withContext(Dispatchers.IO) {
        try {
            val decoder = FrameDecoder()
            val buf = ByteArray(131_072)
            sock.use { s ->
                val input = s.getInputStream()
                while (inboundSessions.containsKey(session.offer.transferId)) {
                    val r = input.read(buf)
                    if (r < 0) break
                    if (r == 0) continue
                    for (frame in decoder.append(buf, 0, r)) {
                        if (frame.type == FrameType.STREAM_CHUNK) {
                            handleInboundChunk(StreamChunkCodec.decode(CryptoEngine.open(frame.payload, key)))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TCP receive closed (allowing BLE failover): ${e.message}")
            if (inboundSessions.containsKey(session.offer.transferId)) {
                session.transport = "蓝牙直连（已降级续传）"
            }
        }
    }

    fun onStreamChunk(slice: StreamChunkSlice) {
        inboundChunkQueue.trySend(slice)
    }

    private suspend fun handleInboundChunk(slice: StreamChunkSlice) {
        val session = inboundSessions[slice.transferId] ?: return
        val desc = session.offer.files.firstOrNull { it.fileIndex == slice.fileIndex } ?: return
        val chunkKey = (slice.fileIndex.toLong() shl 32) or (slice.chunkIndex.toLong() and 0xFFFFFFFFL)

        val (out, written) = synchronized(session) {
            if (!session.seenChunks.add(chunkKey)) return
            val stream = session.fileOutputs.getOrPut(slice.fileIndex) {
                val tmp = File(session.tempDir, "${slice.fileIndex}_${desc.fileName}")
                session.fileTemps[slice.fileIndex] = tmp
                BufferedOutputStream(FileOutputStream(tmp), 128 * 1024)
            }
            stream.write(slice.bytes)
            val w = (session.fileWritten[slice.fileIndex] ?: 0L) + slice.bytes.size
            session.fileWritten[slice.fileIndex] = w
            session.receivedBytes += slice.bytes.size
            stream to w
        }
        if (written >= desc.sizeBytes) runCatching { out.flush() }

        val nowMs = SystemClock.elapsedRealtime()
        val elapsedSec = ((nowMs - session.startedAtMs).coerceAtLeast(50L)) / 1000.0
        val speed = formatSpeed(session.receivedBytes / elapsedSec)
        val progress = (session.receivedBytes.toFloat() / session.totalBytes).coerceIn(0.02f, 0.99f)
        if (nowMs - session.lastProgressEmitMs >= 110L || written >= desc.sizeBytes) {
            session.lastProgressEmitMs = nowMs
            onInboundProgress(TransferProgress(session.offer.transferId, desc.fileName, "正在接收", session.transport, progress, speed, batchTag(session.completedFiles, session.offer.files.size)))
        }

        if (written >= desc.sizeBytes) {
            synchronized(session) {
                session.fileOutputs.remove(slice.fileIndex)?.use { it.flush() }
                session.completedFiles += 1
            }
            val tmpFile = session.fileTemps[slice.fileIndex] ?: return
            val verified = sha256File(tmpFile).equals(desc.sha256Hex, ignoreCase = true)
            val savedUri = if (verified) saveToMediaStore(tmpFile, desc.fileName, desc.mimeType) else null
            clientProvider()?.sendStreamAck(StreamAckMessage(session.offer.transferId, desc.fileIndex, verified, if (verified) null else "SHA-256 校验失败"))
            if (verified) onFileReceived(desc.fileName, desc.mimeType, desc.sizeBytes, savedUri, session.offer.kind == "clipboard_image")

            if (session.offer.files.all { (session.fileWritten[it.fileIndex] ?: 0L) >= it.sizeBytes }) {
                Log.i(TAG, "接收完成 count=${session.offer.files.size} bytes=${session.totalBytes} speed=$speed via=${session.transport}")
                onInboundProgress(TransferProgress(session.offer.transferId, desc.fileName, "已接收", session.transport, 1f, speed, batchTag(session.offer.files.size, session.offer.files.size), completed = true))
                cleanupInbound(session.offer.transferId)
            }
        }
    }

    private fun cleanupInbound(transferId: String) {
        val session = inboundSessions.remove(transferId) ?: return
        synchronized(session) {
            session.fileOutputs.values.forEach { runCatching { it.close() } }
            session.fileOutputs.clear()
        }
        runCatching { session.tempDir.deleteRecursively() }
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
        val lan = ArrayList<String>()
        val vpn = ArrayList<String>()
        val hasWifi = activeWifiNetwork() != null
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return lan to vpn
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        when {
                            hasWifi && (n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("ap")) -> lan.add(host)
                            isTailscaleIpv4(host) -> vpn.add(host)
                        }
                    }
                }
            }
        }
        return lan to vpn
    }

    private fun saveToMediaStore(source: File, fileName: String, mimeType: String): Uri? {
        val isImage = mimeType.startsWith("image/", ignoreCase = true)
        val isVideo = mimeType.startsWith("video/", ignoreCase = true)
        val collection = when {
            isImage -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = if (isImage || isVideo) "${Environment.DIRECTORY_DCIM}/NXLink" else "${Environment.DIRECTORY_DOWNLOADS}/NXLink"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out -> FileInputStream(source).use { it.copyTo(out) } }
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(File(Environment.getExternalStorageDirectory(), "$relPath/$fileName").absolutePath), arrayOf(mimeType), null) }
            uri
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }; null
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, String> {
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            val name = f.name.ifBlank { "file_${System.currentTimeMillis()}" }
            return name to guessMime(name)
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

    private fun batchTag(done: Int, total: Int): String = if (total > 1) "$done/$total" else ""
}
