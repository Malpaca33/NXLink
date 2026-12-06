package com.nxlink.app.transfer

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.FrameDecoder
import com.nxlink.app.protocol.FrameType
import com.nxlink.app.protocol.StreamAckMessage
import com.nxlink.app.protocol.StreamChunkCodec
import com.nxlink.app.protocol.StreamChunkSlice
import com.nxlink.app.protocol.TransferDecisionMessage
import com.nxlink.app.protocol.TransferFileDescriptor
import com.nxlink.app.protocol.TransferOfferMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
    private val onFileReceived: (fileName: String, mimeType: String, sizeBytes: Long, savedUri: Uri?, isClipImage: Boolean) -> Unit,
    private val onFileSent: (fileName: String, count: Int) -> Unit
) {

    companion object {
        private const val TAG = "NXLinkAirDrop"
        private const val BLE_CHUNK_BYTES = 65_536
        private const val TCP_CHUNK_BYTES = 245_760
        private const val TCP_CONNECT_TIMEOUT_MS = 700
        private const val DECISION_TIMEOUT_MS = 15_000L
        private const val MAX_BLE_TOTAL_BYTES = 50L * 1024 * 1024

        fun formatSpeed(bytesPerSec: Double): String = when {
            bytesPerSec >= 1024 * 1024 -> String.format("%.1f MB/s", bytesPerSec / (1024 * 1024))
            bytesPerSec >= 1024 -> String.format("%.0f KB/s", bytesPerSec / 1024)
            bytesPerSec > 0 -> String.format("%.0f B/s", bytesPerSec)
            else -> ""
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class OutboundFile(
        val descriptor: TransferFileDescriptor,
        val localFile: File
    )

    private data class PendingOutbound(
        val transferId: String,
        val files: List<OutboundFile>,
        val serverSocket: ServerSocket?,
        val decisionDeferred: CompletableDeferred<TransferDecisionMessage> = CompletableDeferred()
    )

    private class InboundSession(
        val offer: TransferOfferMessage,
        val transport: String,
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
    }

    private val pendingOutbound = ConcurrentHashMap<String, PendingOutbound>()
    private val inboundSessions = ConcurrentHashMap<String, InboundSession>()
    private val inboundChunkQueue = Channel<StreamChunkSlice>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (slice in inboundChunkQueue) {
                runCatching { handleInboundChunk(slice) }
                    .onFailure { Log.w(TAG, "handleInboundChunk error: ${it.message}") }
            }
        }
    }

    fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val client = clientProvider()
            if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
                onOutboundProgress(
                    TransferProgress(
                        transferId = "err",
                        title = "请先连接到 Mac",
                        direction = "正在发送",
                        transport = "未连接",
                        progress = 0f,
                        error = "当前未连接到 Mac"
                    )
                )
                return@launch
            }

            client.requestHighSpeedLink(true)
            val transferId = UUID.randomUUID().toString().lowercase()
            val stagingDir = File(context.cacheDir, "airdrop_out/$transferId").apply { mkdirs() }
            val stagedFiles = ArrayList<OutboundFile>()

            try {
                onOutboundProgress(TransferProgress(transferId, "正在准备 ${uris.size} 个项目…", "正在发送", "准备中", 0.02f))

                uris.forEachIndexed { idx, uri ->
                    val (name, mime) = queryMeta(uri)
                    val dest = File(stagingDir, "${idx}_$name")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val inputStream = if (uri.scheme == "file" && uri.path != null) {
                        FileInputStream(File(uri.path!!))
                    } else {
                        context.contentResolver.openInputStream(uri)
                    }
                    inputStream?.use { input ->
                        BufferedOutputStream(FileOutputStream(dest), 65_536).use { out ->
                            val buf = ByteArray(65_536)
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                digest.update(buf, 0, r)
                                size += r
                            }
                        }
                    } ?: return@forEachIndexed
                    if (uri.scheme == "file" && uri.path?.contains("/share_stage/") == true) {
                        runCatching { File(uri.path!!).delete() }
                    }

                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    stagedFiles.add(
                        OutboundFile(
                            descriptor = TransferFileDescriptor(idx, name, mime, size, sha),
                            localFile = dest
                        )
                    )
                }

                if (stagedFiles.isEmpty()) {
                    onOutboundProgress(null)
                    return@launch
                }

                val thumbPath = stagedFiles.firstOrNull { it.descriptor.mimeType.startsWith("image/") }?.localFile?.absolutePath

                val (lanIps, vpnIps) = collectLocalIps()
                var serverSocket: ServerSocket? = null
                var tcpPort = 0
                runCatching {
                    val ss = ServerSocket(0)
                    ss.soTimeout = 5_000
                    ss.receiveBufferSize = 512 * 1024
                    serverSocket = ss
                    tcpPort = ss.localPort
                }

                val pending = PendingOutbound(transferId, stagedFiles, serverSocket)
                pendingOutbound[transferId] = pending

                val offer = TransferOfferMessage(
                    transferId = transferId,
                    kind = "airdrop_files",
                    autoAccept = true,
                    tcpPort = tcpPort,
                    lanIps = lanIps,
                    vpnIps = vpnIps,
                    files = stagedFiles.map { it.descriptor }
                )

                val displayTitle = if (stagedFiles.size == 1) stagedFiles[0].descriptor.fileName
                else "${stagedFiles[0].descriptor.fileName} 等 ${stagedFiles.size} 项"

                onOutboundProgress(
                    TransferProgress(
                        transferId = transferId,
                        title = displayTitle,
                        direction = "正在发送",
                        transport = "协商通道",
                        progress = 0.04f,
                        batchLabel = if (stagedFiles.size > 1) "0/${stagedFiles.size}" else "",
                        thumbnailPath = thumbPath
                    )
                )

                if (!client.sendTransferOffer(offer)) {
                    throw IllegalStateException("发送传输请求失败")
                }

                val decision = withTimeoutOrNull(DECISION_TIMEOUT_MS) {
                    pending.decisionDeferred.await()
                } ?: throw IllegalStateException("Mac 响应超时")

                if (!decision.accepted) {
                    throw IllegalStateException(decision.reason ?: "对方已拒绝")
                }

                val useTcp = decision.reason == "tcp" && serverSocket != null
                val startedAt = SystemClock.elapsedRealtime()
                val totalBytes = stagedFiles.sumOf { it.descriptor.sizeBytes }.coerceAtLeast(1L)

                if (useTcp) {
                    streamOutboundViaTcp(client, pending, displayTitle, thumbPath, startedAt, totalBytes)
                } else {
                    serverSocket?.let { runCatching { it.close() } }
                    streamOutboundViaBle(client, pending, displayTitle, thumbPath, startedAt, totalBytes)
                }

                val elapsedSec = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(50L)) / 1000.0
                val avgSpeed = formatSpeed(totalBytes / elapsedSec)
                Log.i(TAG, "批量发送完成 count=${stagedFiles.size} bytes=$totalBytes elapsed=${String.format("%.2f", elapsedSec)}s speed=$avgSpeed via=${if (useTcp) "TCP" else "BLE-2M"}")

                onFileSent(displayTitle, stagedFiles.size)
                onOutboundProgress(
                    TransferProgress(
                        transferId = transferId,
                        title = displayTitle,
                        direction = "已发送",
                        transport = if (useTcp) "高速直连" else "蓝牙兜底",
                        progress = 1f,
                        speedLabel = avgSpeed,
                        batchLabel = if (stagedFiles.size > 1) "${stagedFiles.size}/${stagedFiles.size}" else "",
                        thumbnailPath = thumbPath,
                        completed = true
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "sendUris failed: ${e.message}")
                onOutboundProgress(
                    TransferProgress(
                        transferId = transferId,
                        title = "传输未完成",
                        direction = "正在发送",
                        transport = "失败",
                        progress = 0f,
                        error = e.message ?: "发送失败"
                    )
                )
            } finally {
                pendingOutbound.remove(transferId)?.serverSocket?.let { runCatching { it.close() } }
                runCatching { stagingDir.deleteRecursively() }
            }
        }
    }

    private suspend fun streamOutboundViaTcp(
        client: BleProximityClient,
        pending: PendingOutbound,
        displayTitle: String,
        thumbPath: String?,
        startedAt: Long,
        totalBytes: Long
    ) = withContext(Dispatchers.IO) {
        val key = client.activeSessionKey() ?: throw IllegalStateException("会话密钥不可用")
        val ss = pending.serverSocket ?: throw IllegalStateException("TCP 监听不可用")
        val sock = ss.accept()
        sock.tcpNoDelay = true
        sock.sendBufferSize = 512 * 1024
        sock.use { s ->
            val out = BufferedOutputStream(s.getOutputStream(), 256 * 1024)
            var sent = 0L
            val buf = ByteArray(TCP_CHUNK_BYTES)
            val totalCount = pending.files.size

            pending.files.forEachIndexed { idx, item ->
                var chunkIndex = 0
                BufferedInputStream(FileInputStream(item.localFile), 256 * 1024).use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        val slice = if (r == buf.size) buf else buf.copyOf(r)
                        val plain = StreamChunkCodec.encode(pending.transferId, item.descriptor.fileIndex, chunkIndex++, slice)
                        val frame = CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, plain, key)
                        out.write(frame)
                        sent += r
                        val sec = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(50L)) / 1000.0
                        onOutboundProgress(
                            TransferProgress(
                                transferId = pending.transferId,
                                title = displayTitle,
                                direction = "正在发送",
                                transport = "高速直连",
                                progress = (sent.toFloat() / totalBytes).coerceIn(0.05f, 0.99f),
                                speedLabel = formatSpeed(sent / sec),
                                batchLabel = if (totalCount > 1) "${idx + 1}/$totalCount" else "",
                                thumbnailPath = thumbPath
                            )
                        )
                    }
                }
            }
            out.flush()
        }
    }

    private suspend fun streamOutboundViaBle(
        client: BleProximityClient,
        pending: PendingOutbound,
        displayTitle: String,
        thumbPath: String?,
        startedAt: Long,
        totalBytes: Long
    ) {
        if (totalBytes > MAX_BLE_TOTAL_BYTES) {
            throw IllegalStateException("文件超过 50MB，请连同一 Wi-Fi 后发送")
        }
        var sent = 0L
        val buf = ByteArray(BLE_CHUNK_BYTES)
        val totalCount = pending.files.size

        pending.files.forEachIndexed { idx, item ->
            var chunkIndex = 0
            BufferedInputStream(FileInputStream(item.localFile), 128 * 1024).use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    val slice = if (r == buf.size) buf else buf.copyOf(r)
                    val ok = client.sendStreamChunk(pending.transferId, item.descriptor.fileIndex, chunkIndex++, slice)
                    if (!ok) throw IllegalStateException("蓝牙链路中断")
                    sent += r
                    val sec = ((SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(100L)) / 1000.0
                    onOutboundProgress(
                        TransferProgress(
                            transferId = pending.transferId,
                            title = displayTitle,
                            direction = "正在发送",
                            transport = "蓝牙兜底",
                            progress = (sent.toFloat() / totalBytes).coerceIn(0.05f, 0.99f),
                            speedLabel = formatSpeed(sent / sec),
                            batchLabel = if (totalCount > 1) "${idx + 1}/$totalCount" else "",
                            thumbnailPath = thumbPath
                        )
                    )
                }
            }
        }
    }

    fun onTransferDecision(decision: TransferDecisionMessage) {
        pendingOutbound[decision.transferId]?.decisionDeferred?.complete(decision)
    }

    fun onStreamAck(ack: StreamAckMessage) {
        Log.i(TAG, "对端确认接收 transfer=${ack.transferId} file=${ack.fileIndex} ok=${ack.verified}")
    }

    fun onTransferOffer(offer: TransferOfferMessage) {
        scope.launch {
            val client = clientProvider() ?: return@launch
            client.requestHighSpeedLink(true)
            val tempDir = File(context.cacheDir, "airdrop_in/${offer.transferId}").apply { mkdirs() }

            val candidateIps = (listOf("127.0.0.1") + offer.lanIps + offer.vpnIps).distinct()
            val tcpSocket = if (offer.tcpPort > 0) raceTcpConnect(candidateIps, offer.tcpPort) else null
            val isUsb = tcpSocket?.inetAddress?.hostAddress == "127.0.0.1"
            val transport = if (isUsb) "USB 高速" else if (tcpSocket != null) "Wi-Fi 高速" else "蓝牙兜底"
            val session = InboundSession(offer, transport, tempDir)
            inboundSessions[offer.transferId] = session

            client.sendTransferDecision(
                TransferDecisionMessage(
                    transferId = offer.transferId,
                    accepted = true,
                    reason = if (tcpSocket != null) "tcp" else "ble"
                )
            )

            val title = offer.files.firstOrNull()?.fileName ?: "接收文件"
            onInboundProgress(
                TransferProgress(
                    transferId = offer.transferId,
                    title = title,
                    direction = "正在接收",
                    transport = transport,
                    progress = 0.02f,
                    batchLabel = if (offer.files.size > 1) "0/${offer.files.size}" else ""
                )
            )

            if (tcpSocket != null) {
                receiveViaTcp(tcpSocket, session, client)
            }
        }
    }

    private suspend fun raceTcpConnect(ips: List<String>, port: Int): Socket? = withContext(Dispatchers.IO) {
        if (ips.isEmpty()) return@withContext null
        val winner = CompletableDeferred<Socket?>()
        val remaining = java.util.concurrent.atomic.AtomicInteger(ips.size)
        val jobs = ips.map { ip ->
            async {
                val sock = runCatching {
                    Socket().apply {
                        tcpNoDelay = true
                        receiveBufferSize = 512 * 1024
                        connect(InetSocketAddress(ip, port), TCP_CONNECT_TIMEOUT_MS)
                        soTimeout = 15_000
                    }
                }.getOrNull()
                if (sock != null) {
                    if (!winner.complete(sock)) runCatching { sock.close() }
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val result = withTimeoutOrNull(TCP_CONNECT_TIMEOUT_MS.toLong() + 150L) {
            winner.await()
        }
        jobs.forEach { it.cancel() }
        result
    }

    private suspend fun receiveViaTcp(sock: Socket, session: InboundSession, client: BleProximityClient) {
        withContext(Dispatchers.IO) {
            try {
                val key = client.activeSessionKey() ?: throw IllegalStateException("会话密钥不可用")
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
                                val plain = CryptoEngine.open(frame.payload, key)
                                val slice = StreamChunkCodec.decode(plain)
                                handleInboundChunk(slice)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "TCP receive error: ${e.message}")
                cleanupInbound(session.offer.transferId)
            }
        }
    }

    fun onStreamChunk(slice: StreamChunkSlice) {
        inboundChunkQueue.trySend(slice)
    }

    private suspend fun handleInboundChunk(slice: StreamChunkSlice) {
        val session = inboundSessions[slice.transferId] ?: return
        val desc = session.offer.files.firstOrNull { it.fileIndex == slice.fileIndex } ?: return

        val out = synchronized(session) {
            session.fileOutputs.getOrPut(slice.fileIndex) {
                val tmp = File(session.tempDir, "${slice.fileIndex}_${desc.fileName}")
                session.fileTemps[slice.fileIndex] = tmp
                BufferedOutputStream(FileOutputStream(tmp), 128 * 1024)
            }
        }

        out.write(slice.bytes)
        val written = synchronized(session) {
            val w = (session.fileWritten[slice.fileIndex] ?: 0L) + slice.bytes.size
            session.fileWritten[slice.fileIndex] = w
            session.receivedBytes += slice.bytes.size
            w
        }

        val nowMs = SystemClock.elapsedRealtime()
        val elapsedSec = ((nowMs - session.startedAtMs).coerceAtLeast(100L)) / 1000.0
        val speed = formatSpeed(session.receivedBytes / elapsedSec)
        val progress = (session.receivedBytes.toFloat() / session.totalBytes).coerceIn(0.02f, 0.99f)
        if (nowMs - session.lastProgressEmitMs >= 120L || written >= desc.sizeBytes) {
            session.lastProgressEmitMs = nowMs
            onInboundProgress(
                TransferProgress(
                    transferId = session.offer.transferId,
                    title = desc.fileName,
                    direction = "正在接收",
                    transport = session.transport,
                    progress = progress,
                    speedLabel = speed,
                    batchLabel = if (session.offer.files.size > 1) "${session.completedFiles}/${session.offer.files.size}" else ""
                )
            )
        }

        if (written >= desc.sizeBytes) {
            synchronized(session) {
                session.fileOutputs.remove(slice.fileIndex)?.use { it.flush() }
                session.completedFiles += 1
            }
            val tmpFile = session.fileTemps[slice.fileIndex] ?: return
            val actualSha = sha256File(tmpFile)
            val verified = actualSha.equals(desc.sha256Hex, ignoreCase = true)

            val savedUri = if (verified) saveToMediaStore(tmpFile, desc.fileName, desc.mimeType) else null
            clientProvider()?.sendStreamAck(
                StreamAckMessage(
                    transferId = session.offer.transferId,
                    fileIndex = desc.fileIndex,
                    verified = verified,
                    error = if (verified) null else "SHA-256 校验失败"
                )
            )

            if (verified) {
                val isClipImg = session.offer.kind == "clipboard_image"
                onFileReceived(desc.fileName, desc.mimeType, desc.sizeBytes, savedUri, isClipImg)
            }

            val allDone = session.offer.files.all { f ->
                (session.fileWritten[f.fileIndex] ?: 0L) >= f.sizeBytes
            }
            if (allDone) {
                Log.i(TAG, "批量接收完成 count=${session.offer.files.size} bytes=${session.totalBytes} speed=$speed via=${session.transport}")
                onInboundProgress(
                    TransferProgress(
                        transferId = session.offer.transferId,
                        title = desc.fileName,
                        direction = "已接收",
                        transport = session.transport,
                        progress = 1f,
                        speedLabel = speed,
                        batchLabel = if (session.offer.files.size > 1) "${session.offer.files.size}/${session.offer.files.size}" else "",
                        completed = true
                    )
                )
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

    private fun saveToMediaStore(source: File, fileName: String, mimeType: String): Uri? {
        val isImage = mimeType.startsWith("image/", ignoreCase = true)
        val isVideo = mimeType.startsWith("video/", ignoreCase = true)
        val collection = when {
            isImage -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = when {
            isImage || isVideo -> "${Environment.DIRECTORY_DCIM}/NXLink"
            else -> "${Environment.DIRECTORY_DOWNLOADS}/NXLink"
        }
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
                FileInputStream(source).use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            // Trigger immediate MediaScanner refresh so native Gallery shows it instantly
            val realPath = File(Environment.getExternalStorageDirectory(), "$relPath/$fileName").absolutePath
            runCatching { MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf(mimeType), null) }
            uri
        } catch (e: Exception) {
            Log.w(TAG, "saveToMediaStore failed: ${e.message}")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, String> {
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            val name = f.name.ifBlank { "file_${System.currentTimeMillis()}" }
            return name to guessMime(name)
        }
        var name = "file_${System.currentTimeMillis()}"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        val mime = context.contentResolver.getType(uri) ?: guessMime(name)
        return name to mime
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(65_536)
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun collectLocalIps(): Pair<List<String>, List<String>> {
        val lan = ArrayList<String>()
        val vpn = ArrayList<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return lan to vpn
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        when {
                            n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("ap") -> lan.add(host)
                            n.startsWith("tun") || n.startsWith("tailscale") -> vpn.add(host)
                        }
                    }
                }
            }
        }
        return lan to vpn
    }
}
