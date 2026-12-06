package com.nxlink.app.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.nxlink.app.ble.BleProximityClient
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.FrameDecoder
import com.nxlink.app.protocol.FrameType
import com.nxlink.app.protocol.NXLinkProtocol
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    val completed: Boolean = false,
    val error: String? = null
)

class AirDropManager(
    private val context: Context,
    private val clientProvider: () -> BleProximityClient?,
    private val onProgress: (TransferProgress?) -> Unit,
    private val onFileReceived: (fileName: String, mimeType: String, savedUri: Uri?, isClipImage: Boolean) -> Unit,
    private val onFileSent: (fileName: String) -> Unit
) {

    companion object {
        private const val TAG = "NXLinkAirDrop"
        private const val BLE_CHUNK_BYTES = 24_576
        private const val TCP_CHUNK_BYTES = 131_072
        private const val TCP_CONNECT_TIMEOUT_MS = 1_200
        private const val DECISION_TIMEOUT_MS = 15_000L
        private const val MAX_BLE_TOTAL_BYTES = 25L * 1024 * 1024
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
        val tempDir: File
    ) {
        val totalBytes: Long = offer.files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var receivedBytes: Long = 0L
        val fileOutputs = HashMap<Int, FileOutputStream>()
        val fileWritten = HashMap<Int, Long>()
        val fileTemps = HashMap<Int, File>()
    }

    private val pendingOutbound = ConcurrentHashMap<String, PendingOutbound>()
    private val inboundSessions = ConcurrentHashMap<String, InboundSession>()

    fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val client = clientProvider()
            if (client == null || client.currentState != BleProximityClient.LinkState.ACTIVE) {
                onProgress(
                    TransferProgress(
                        transferId = "err",
                        title = "请先连接到 Mac",
                        direction = "发到 Mac",
                        transport = "未连接",
                        progress = 0f,
                        error = "当前未连接到 Mac"
                    )
                )
                return@launch
            }

            val transferId = UUID.randomUUID().toString().lowercase()
            val stagingDir = File(context.cacheDir, "airdrop_out/$transferId").apply { mkdirs() }
            val stagedFiles = ArrayList<OutboundFile>()

            try {
                onProgress(TransferProgress(transferId, "正在准备文件…", "发到 Mac", "准备中", 0.02f))

                uris.forEachIndexed { idx, uri ->
                    val (name, mime) = queryMeta(uri)
                    val dest = File(stagingDir, "${idx}_$name")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(dest).use { out ->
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

                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    stagedFiles.add(
                        OutboundFile(
                            descriptor = TransferFileDescriptor(idx, name, mime, size, sha),
                            localFile = dest
                        )
                    )
                }

                if (stagedFiles.isEmpty()) {
                    onProgress(null)
                    return@launch
                }

                val lanIps = collectLanIpv4()
                var serverSocket: ServerSocket? = null
                var tcpPort = 0
                if (lanIps.isNotEmpty()) {
                    runCatching {
                        val ss = ServerSocket(0)
                        ss.soTimeout = 5_000
                        serverSocket = ss
                        tcpPort = ss.localPort
                    }
                }

                val pending = PendingOutbound(transferId, stagedFiles, serverSocket)
                pendingOutbound[transferId] = pending

                val offer = TransferOfferMessage(
                    transferId = transferId,
                    kind = "airdrop_files",
                    autoAccept = true,
                    tcpPort = tcpPort,
                    lanIps = lanIps,
                    vpnIps = emptyList(),
                    files = stagedFiles.map { it.descriptor }
                )

                val displayTitle = if (stagedFiles.size == 1) stagedFiles[0].descriptor.fileName
                else "${stagedFiles[0].descriptor.fileName} 等 ${stagedFiles.size} 项"

                onProgress(TransferProgress(transferId, displayTitle, "发到 Mac", "等待接收", 0.05f))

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
                if (useTcp) {
                    streamOutboundViaTcp(client, pending, displayTitle)
                } else {
                    serverSocket?.let { runCatching { it.close() } }
                    streamOutboundViaBle(client, pending, displayTitle)
                }

                onFileSent(displayTitle)
                onProgress(
                    TransferProgress(
                        transferId = transferId,
                        title = displayTitle,
                        direction = "发到 Mac",
                        transport = if (useTcp) "Wi-Fi 高速" else "蓝牙直连",
                        progress = 1f,
                        completed = true
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "sendUris failed: ${e.message}")
                onProgress(
                    TransferProgress(
                        transferId = transferId,
                        title = "传输未完成",
                        direction = "发到 Mac",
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
        displayTitle: String
    ) = withContext(Dispatchers.IO) {
        val key = client.activeSessionKey() ?: throw IllegalStateException("会话密钥不可用")
        val ss = pending.serverSocket ?: throw IllegalStateException("TCP 监听不可用")
        val sock = ss.accept()
        sock.use { s ->
            val out = s.getOutputStream()
            val total = pending.files.sumOf { it.descriptor.sizeBytes }.coerceAtLeast(1L)
            var sent = 0L
            val buf = ByteArray(TCP_CHUNK_BYTES)

            for (item in pending.files) {
                var chunkIndex = 0
                FileInputStream(item.localFile).use { input ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        val slice = if (r == buf.size) buf else buf.copyOf(r)
                        val plain = StreamChunkCodec.encode(pending.transferId, item.descriptor.fileIndex, chunkIndex++, slice)
                        val frame = CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, plain, key)
                        out.write(frame)
                        sent += r
                        onProgress(
                            TransferProgress(
                                pending.transferId,
                                displayTitle,
                                "发到 Mac",
                                "Wi-Fi 高速",
                                (sent.toFloat() / total).coerceIn(0.05f, 0.99f)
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
        displayTitle: String
    ) {
        val total = pending.files.sumOf { it.descriptor.sizeBytes }.coerceAtLeast(1L)
        if (total > MAX_BLE_TOTAL_BYTES) {
            throw IllegalStateException("文件超过 25MB，请连同一 Wi-Fi 后发送")
        }
        var sent = 0L
        val buf = ByteArray(BLE_CHUNK_BYTES)

        for (item in pending.files) {
            var chunkIndex = 0
            FileInputStream(item.localFile).use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    val slice = if (r == buf.size) buf else buf.copyOf(r)
                    val ok = client.sendStreamChunk(pending.transferId, item.descriptor.fileIndex, chunkIndex++, slice)
                    if (!ok) throw IllegalStateException("蓝牙链路中断")
                    sent += r
                    onProgress(
                        TransferProgress(
                            pending.transferId,
                            displayTitle,
                            "发到 Mac",
                            "蓝牙直连",
                            (sent.toFloat() / total).coerceIn(0.05f, 0.99f)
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
        Log.i(TAG, "收到对端 ACK transfer=${ack.transferId} file=${ack.fileIndex} ok=${ack.verified}")
    }

    fun onTransferOffer(offer: TransferOfferMessage) {
        scope.launch {
            val client = clientProvider() ?: return@launch
            val tempDir = File(context.cacheDir, "airdrop_in/${offer.transferId}").apply { mkdirs() }

            var tcpSocket: Socket? = null
            if (offer.tcpPort > 0 && offer.lanIps.isNotEmpty()) {
                for (ip in offer.lanIps) {
                    val sock = runCatching {
                        Socket().apply {
                            connect(InetSocketAddress(ip, offer.tcpPort), TCP_CONNECT_TIMEOUT_MS)
                            soTimeout = 15_000
                        }
                    }.getOrNull()
                    if (sock != null) {
                        tcpSocket = sock
                        break
                    }
                }
            }

            val transport = if (tcpSocket != null) "Wi-Fi 高速" else "蓝牙直连"
            val session = InboundSession(offer, transport, tempDir)
            inboundSessions[offer.transferId] = session

            val decision = TransferDecisionMessage(
                transferId = offer.transferId,
                accepted = true,
                reason = if (tcpSocket != null) "tcp" else "ble"
            )
            client.sendTransferDecision(decision)

            val title = offer.files.firstOrNull()?.fileName ?: "接收文件"
            onProgress(TransferProgress(offer.transferId, title, "来自 Mac", transport, 0.02f))

            if (tcpSocket != null) {
                receiveViaTcp(tcpSocket, session, client)
            }
        }
    }

    private suspend fun receiveViaTcp(sock: Socket, session: InboundSession, client: BleProximityClient) {
        withContext(Dispatchers.IO) {
            try {
                val key = client.activeSessionKey() ?: throw IllegalStateException("会话密钥不可用")
                val decoder = FrameDecoder()
                val buf = ByteArray(65_536)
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
        scope.launch { handleInboundChunk(slice) }
    }

    private suspend fun handleInboundChunk(slice: StreamChunkSlice) {
        val session = inboundSessions[slice.transferId] ?: return
        val desc = session.offer.files.firstOrNull { it.fileIndex == slice.fileIndex } ?: return

        val out = synchronized(session) {
            session.fileOutputs.getOrPut(slice.fileIndex) {
                val tmp = File(session.tempDir, "${slice.fileIndex}_${desc.fileName}")
                session.fileTemps[slice.fileIndex] = tmp
                FileOutputStream(tmp)
            }
        }

        out.write(slice.bytes)
        val written = synchronized(session) {
            val w = (session.fileWritten[slice.fileIndex] ?: 0L) + slice.bytes.size
            session.fileWritten[slice.fileIndex] = w
            session.receivedBytes += slice.bytes.size
            w
        }

        val progress = (session.receivedBytes.toFloat() / session.totalBytes).coerceIn(0.02f, 0.99f)
        onProgress(
            TransferProgress(
                transferId = session.offer.transferId,
                title = desc.fileName,
                direction = "来自 Mac",
                transport = session.transport,
                progress = progress
            )
        )

        if (written >= desc.sizeBytes) {
            synchronized(session) {
                session.fileOutputs.remove(slice.fileIndex)?.close()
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
                onFileReceived(desc.fileName, desc.mimeType, savedUri, isClipImg)
            }

            val allDone = session.offer.files.all { f ->
                (session.fileWritten[f.fileIndex] ?: 0L) >= f.sizeBytes
            }
            if (allDone) {
                onProgress(
                    TransferProgress(
                        transferId = session.offer.transferId,
                        title = desc.fileName,
                        direction = "来自 Mac",
                        transport = session.transport,
                        progress = 1f,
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
        val collection = if (isImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = if (isImage) {
            "${Environment.DIRECTORY_PICTURES}/NXLink"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/NXLink"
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
            uri
        } catch (e: Exception) {
            Log.w(TAG, "saveToMediaStore failed: ${e.message}")
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, String> {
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
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        "zip" -> "application/zip"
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

    private fun collectLanIpv4(): List<String> {
        val ips = ArrayList<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                if (!n.startsWith("wlan") && !n.startsWith("eth") && !n.startsWith("ap")) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        }
        return ips
    }
}
