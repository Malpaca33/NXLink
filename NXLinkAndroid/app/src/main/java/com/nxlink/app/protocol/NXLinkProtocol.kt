package com.nxlink.app.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object NXLinkProtocol {
    const val MAGIC_0: Byte = 0x4E
    const val MAGIC_1: Byte = 0x58
    const val VERSION: Byte = 0x01
    const val HEADER_LENGTH = 8
    const val MAX_PAYLOAD = 300_000
    const val INLINE_TEXT_LIMIT = 32_768
    const val MASTER_KEY_BYTES = 32
    const val HANDSHAKE_NONCE_BYTES = 16
    const val SESSION_KEY_BYTES = 32
    const val AEAD_NONCE_BYTES = 12
    const val AEAD_OVERHEAD = 28
    const val SESSION_INFO = "NXLink-v1-SessionKey"
    const val SESSION_INFO_PFS = "NXLink-v2-PFS-SessionKey"
    const val PIN6_SALT = "NXLink-PIN6-Salt-v1"
    const val PIN6_INFO = "NXLink-PIN6-MasterKey-v1"
    const val PAIR_FINGERPRINT_PREFIX = "NXLink-Fingerprint-v1:"
    const val SESSION_FINGERPRINT_PREFIX = "NXLink-SessionFP-v1:"
    const val X25519_KEY_BYTES = 32
    const val AUTH_PREFIX = "AUTH:"
    const val SERVICE_UUID_STRING = "7E400001-B5A3-F393-E0A9-E50E24DCCA9E"
    const val PSM_UUID_STRING = "7E400002-B5A3-F393-E0A9-E50E24DCCA9E"
    const val RFCOMM_UUID_STRING = "7E400003-B5A3-F393-E0A9-E50E24DCCA9E"
    val SERVICE_UUID: UUID = UUID.fromString(SERVICE_UUID_STRING)
    val PSM_UUID: UUID = UUID.fromString(PSM_UUID_STRING)
    val RFCOMM_UUID: UUID = UUID.fromString(RFCOMM_UUID_STRING)
    const val HEARTBEAT_INTERVAL_MS = 20_000L
    const val HEARTBEAT_TIMEOUT_MS = 60_000L
    const val CLIP_POLL_INTERVAL_MS = 350L
    const val STREAM_CHUNK_HEADER = 24
    const val CHUNK_BODY_LIMIT = 262_144
    const val MAX_SINGLE_FILE_BYTES = 4_294_967_295L
    const val MAX_BLE_TOTAL_BYTES = 100L * 1024 * 1024

    fun sanitizeFileName(raw: String, fallbackIndex: Int): String {
        val last = raw.substringAfterLast('/').substringAfterLast('\\')
        var cleaned = last
            .replace('/', '_')
            .replace('\\', '_')
            .replace(':', '_')
            .replace("\u0000", "")
            .trim()
        while (cleaned.startsWith('.')) cleaned = cleaned.substring(1)
        cleaned = cleaned.replace("..", "_")
        return cleaned.ifEmpty { "file_$fallbackIndex" }
    }
}

enum class FrameType(val code: Byte) {
    HELLO_AUTH(0x01),
    CLIP_INLINE(0x02),
    TRANSFER_OFFER(0x03),
    TRANSFER_DECISION(0x04),
    STREAM_CHUNK(0x05),
    STREAM_ACK(0x06),
    PING_PONG(0x07),
    TRANSFER_UPGRADE(0x08),
    TRANSFER_CANCEL(0x09),
    NOTIFICATION_SYNC(0x0A);

    val isEncrypted: Boolean get() = this != HELLO_AUTH
    companion object {
        fun of(code: Byte): FrameType? = entries.firstOrNull { it.code == code }
    }
}

class NXProtocolException(message: String) : Exception(message)

data class NXFrame(val type: FrameType, val payload: ByteArray)

object FrameCodec {
    fun encode(type: FrameType, payload: ByteArray): ByteArray {
        require(payload.size <= NXLinkProtocol.MAX_PAYLOAD) { "载荷 ${payload.size} 超限" }
        val out = ByteArray(NXLinkProtocol.HEADER_LENGTH + payload.size)
        ByteBuffer.wrap(out, 0, NXLinkProtocol.HEADER_LENGTH).order(ByteOrder.BIG_ENDIAN).apply {
            put(NXLinkProtocol.MAGIC_0); put(NXLinkProtocol.MAGIC_1); put(NXLinkProtocol.VERSION); put(type.code); putInt(payload.size)
        }
        System.arraycopy(payload, 0, out, NXLinkProtocol.HEADER_LENGTH, payload.size)
        return out
    }
}

class FrameDecoder(initialCapacity: Int = 300_008) {
    private var buffer = ByteArray(initialCapacity.coerceAtLeast(16 * 1024))
    private var start = 0
    private var end = 0
    val bufferedBytes: Int get() = end - start

    fun append(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<NXFrame> {
        if (length <= 0) return emptyList()
        if (end + length > buffer.size) {
            var n = buffer.size
            while (n < end + length) n *= 2
            buffer = buffer.copyOf(n)
        }
        System.arraycopy(chunk, offset, buffer, end, length)
        end += length

        val frames = ArrayList<NXFrame>()
        while (end - start >= NXLinkProtocol.HEADER_LENGTH) {
            if (buffer[start] != NXLinkProtocol.MAGIC_0 || buffer[start + 1] != NXLinkProtocol.MAGIC_1) throw NXProtocolException("非法魔数")
            if (buffer[start + 2] != NXLinkProtocol.VERSION) throw NXProtocolException("不支持的版本 ${buffer[start + 2]}")
            val type = FrameType.of(buffer[start + 3]) ?: throw NXProtocolException("未知帧类型 ${buffer[start + 3]}")
            val len = ((buffer[start + 4].toInt() and 0xFF) shl 24) or ((buffer[start + 5].toInt() and 0xFF) shl 16) or
                ((buffer[start + 6].toInt() and 0xFF) shl 8) or (buffer[start + 7].toInt() and 0xFF)
            if (len < 0 || len > NXLinkProtocol.MAX_PAYLOAD) throw NXProtocolException("载荷长度 $len 超限")
            val frameLen = NXLinkProtocol.HEADER_LENGTH + len
            if (end - start < frameLen) break
            frames.add(NXFrame(type, buffer.copyOfRange(start + NXLinkProtocol.HEADER_LENGTH, start + frameLen)))
            start += frameLen
        }
        if (start > 0) {
            val rem = end - start
            if (rem > 0) System.arraycopy(buffer, start, buffer, 0, rem)
            start = 0; end = rem
        }
        return frames
    }

    fun reset() { start = 0; end = 0 }
}

private fun JSONObject.optNullableString(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)

private fun JSONArray?.toStringList(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it, "") }

data class HelloAuthMessage(
    val step: Int,
    val role: String,
    val deviceId: String,
    val deviceName: String,
    val nonceB64: String?,
    val authHmacB64: String?,
    val ephemeralPubB64: String? = null,
    val deviceModel: String? = null,
    val btClassicAddr: String? = null,
    val rfcommChannel: Int? = null,
    val lanIps: List<String>? = null,
    val vpnIps: List<String>? = null,
    val tcpPort: Int? = null
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("step", step); put("role", role); put("deviceId", deviceId); put("deviceName", deviceName)
        put("nonceB64", nonceB64 ?: JSONObject.NULL); put("authHmacB64", authHmacB64 ?: JSONObject.NULL)
        if (ephemeralPubB64 != null) put("ephemeralPubB64", ephemeralPubB64)
        if (deviceModel != null) put("deviceModel", deviceModel)
        if (btClassicAddr != null) put("btClassicAddr", btClassicAddr)
        if (rfcommChannel != null) put("rfcommChannel", rfcommChannel)
        if (!lanIps.isNullOrEmpty()) put("lanIps", JSONArray(lanIps))
        if (!vpnIps.isNullOrEmpty()) put("vpnIps", JSONArray(vpnIps))
        if (tcpPort != null) put("tcpPort", tcpPort)
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        fun parse(bytes: ByteArray): HelloAuthMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            val ch = if (has("rfcommChannel") && !isNull("rfcommChannel")) optInt("rfcommChannel") else null
            val lans = optJSONArray("lanIps")?.toStringList()?.takeIf { it.isNotEmpty() }
            val vpns = optJSONArray("vpnIps")?.toStringList()?.takeIf { it.isNotEmpty() }
            val port = if (has("tcpPort") && !isNull("tcpPort")) optInt("tcpPort") else null
            HelloAuthMessage(
                getInt("step"),
                optString("role", "android"),
                optString("deviceId", ""),
                optString("deviceName", ""),
                optNullableString("nonceB64"),
                optNullableString("authHmacB64"),
                optNullableString("ephemeralPubB64"),
                optNullableString("deviceModel"),
                optNullableString("btClassicAddr"),
                ch,
                lans,
                vpns,
                port
            )
        }
    }
}

data class ClipInlineMessage(val clipId: String, val mimeType: String, val sha256Hex: String, val timestampMs: Long, val text: String) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("clipId", clipId); put("mimeType", mimeType); put("sha256Hex", sha256Hex); put("timestampMs", timestampMs); put("text", text)
    }.toString().toByteArray(Charsets.UTF_8)

    fun verifyIntegrity(): Boolean = CryptoEngine.sha256Hex(text.toByteArray(Charsets.UTF_8)) == sha256Hex

    companion object {
        fun create(text: String): ClipInlineMessage {
            val raw = text.toByteArray(Charsets.UTF_8)
            require(raw.size <= NXLinkProtocol.INLINE_TEXT_LIMIT) { "文本超限" }
            return ClipInlineMessage(UUID.randomUUID().toString(), "text/plain", CryptoEngine.sha256Hex(raw), System.currentTimeMillis(), text)
        }
        fun parse(bytes: ByteArray): ClipInlineMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            ClipInlineMessage(getString("clipId"), optString("mimeType", "text/plain"), getString("sha256Hex"), optLong("timestampMs", 0L), getString("text"))
        }
    }
}

data class PingPongMessage(
    val ping: Boolean,
    val ts: Long,
    val reportedChannel: String? = null,
    val apIsolated: Boolean? = null,
    val lanIps: List<String>? = null,
    val vpnIps: List<String>? = null
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("ping", ping)
        put("ts", ts)
        if (reportedChannel != null) put("reportedChannel", reportedChannel)
        if (apIsolated != null) put("apIsolated", apIsolated)
        if (lanIps != null) put("lanIps", JSONArray().apply { lanIps.forEach { put(it) } })
        if (vpnIps != null) put("vpnIps", JSONArray().apply { vpnIps.forEach { put(it) } })
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        fun parse(bytes: ByteArray): PingPongMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            val iso = if (has("apIsolated") && !isNull("apIsolated")) optBoolean("apIsolated") else null
            val lan = if (has("lanIps") && !isNull("lanIps")) {
                optJSONArray("lanIps")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } } }
            } else null
            val vpn = if (has("vpnIps") && !isNull("vpnIps")) {
                optJSONArray("vpnIps")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } } }
            } else null
            PingPongMessage(
                optBoolean("ping", true),
                optLong("ts", 0L),
                optNullableString("reportedChannel"),
                iso,
                lan,
                vpn
            )
        }
    }
}

data class TransferFileDescriptor(val fileIndex: Int, val fileName: String, val mimeType: String, val sizeBytes: Long, val sha256Hex: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fileIndex", fileIndex); put("fileName", fileName); put("mimeType", mimeType); put("sizeBytes", sizeBytes); put("sha256Hex", sha256Hex)
    }
    companion object {
        fun parse(j: JSONObject) = TransferFileDescriptor(j.getInt("fileIndex"), j.getString("fileName"), j.optString("mimeType", "application/octet-stream"), j.getLong("sizeBytes"), j.getString("sha256Hex"))
    }
}

data class TransferOfferMessage(
    val transferId: String,
    val kind: String,
    val autoAccept: Boolean,
    val tcpPort: Int,
    val lanIps: List<String>,
    val vpnIps: List<String>,
    val files: List<TransferFileDescriptor>,
    val btClassicAddr: String? = null,
    val rfcommChannel: Int? = null
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("transferId", transferId); put("kind", kind); put("autoAccept", autoAccept); put("tcpPort", tcpPort)
        put("lanIps", JSONArray(lanIps)); put("vpnIps", JSONArray(vpnIps)); put("files", JSONArray(files.map { it.toJson() }))
        if (btClassicAddr != null) put("btClassicAddr", btClassicAddr)
        if (rfcommChannel != null) put("rfcommChannel", rfcommChannel)
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        fun parse(bytes: ByteArray): TransferOfferMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            val arr = getJSONArray("files")
            val ch = if (has("rfcommChannel") && !isNull("rfcommChannel")) optInt("rfcommChannel") else null
            TransferOfferMessage(
                getString("transferId"),
                getString("kind"),
                optBoolean("autoAccept", false),
                getInt("tcpPort"),
                optJSONArray("lanIps").toStringList(),
                optJSONArray("vpnIps").toStringList(),
                (0 until arr.length()).map { TransferFileDescriptor.parse(arr.getJSONObject(it)) },
                optNullableString("btClassicAddr"),
                ch
            )
        }
    }
}

data class TransferCancelMessage(val transferId: String, val reason: String? = null) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("transferId", transferId); put("reason", reason ?: JSONObject.NULL)
    }.toString().toByteArray(Charsets.UTF_8)
    companion object {
        fun parse(bytes: ByteArray): TransferCancelMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            TransferCancelMessage(getString("transferId"), optNullableString("reason"))
        }
    }
}

data class TransferDecisionMessage(val transferId: String, val accepted: Boolean, val reason: String?) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("transferId", transferId); put("accepted", accepted); put("reason", reason ?: JSONObject.NULL)
    }.toString().toByteArray(Charsets.UTF_8)
    companion object {
        fun parse(bytes: ByteArray): TransferDecisionMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            TransferDecisionMessage(getString("transferId"), getBoolean("accepted"), optNullableString("reason"))
        }
    }
}

data class TransferUpgradeMessage(
    val transferId: String,
    val tcpPort: Int,
    val lanIps: List<String>,
    val ack: Boolean,
    val ackedOffsets: List<Long>? = null,
    val upgradeEpoch: Int? = null,
    val vpnIps: List<String>? = null
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("transferId", transferId); put("tcpPort", tcpPort); put("lanIps", JSONArray(lanIps)); put("ack", ack)
        if (ackedOffsets != null) put("ackedOffsets", JSONArray(ackedOffsets))
        if (upgradeEpoch != null) put("upgradeEpoch", upgradeEpoch)
        if (!vpnIps.isNullOrEmpty()) put("vpnIps", JSONArray(vpnIps))
    }.toString().toByteArray(Charsets.UTF_8)
    companion object {
        fun parse(bytes: ByteArray): TransferUpgradeMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            val offsets = optJSONArray("ackedOffsets")?.let { arr -> (0 until arr.length()).map { arr.optLong(it, 0L) } }
            val epoch = if (has("upgradeEpoch") && !isNull("upgradeEpoch")) optInt("upgradeEpoch") else null
            val vpns = optJSONArray("vpnIps")?.toStringList()?.takeIf { it.isNotEmpty() }
            TransferUpgradeMessage(getString("transferId"), optInt("tcpPort", 0), optJSONArray("lanIps").toStringList(), optBoolean("ack", false), offsets, epoch, vpns)
        }
    }
}

data class NotificationSyncMessage(
    val id: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val body: String,
    val otpCode: String?,
    val timestampMs: Long,
    val isOtp: Boolean
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("id", id)
        put("packageName", packageName)
        put("appName", appName)
        put("title", title)
        put("body", body)
        put("otpCode", otpCode ?: JSONObject.NULL)
        put("timestampMs", timestampMs)
        put("isOtp", isOtp)
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        fun parse(bytes: ByteArray): NotificationSyncMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            NotificationSyncMessage(
                getString("id"),
                optString("packageName", ""),
                optString("appName", ""),
                optString("title", ""),
                optString("body", ""),
                optNullableString("otpCode"),
                optLong("timestampMs", 0L),
                optBoolean("isOtp", false)
            )
        }
    }
}

data class StreamAckMessage(val transferId: String, val fileIndex: Int, val verified: Boolean, val error: String?) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("transferId", transferId); put("fileIndex", fileIndex); put("verified", verified); put("error", error ?: JSONObject.NULL)
    }.toString().toByteArray(Charsets.UTF_8)
    companion object {
        fun parse(bytes: ByteArray): StreamAckMessage = JSONObject(String(bytes, Charsets.UTF_8)).run {
            StreamAckMessage(getString("transferId"), getInt("fileIndex"), getBoolean("verified"), optNullableString("error"))
        }
    }
}

data class StreamChunkSlice(val transferId: String, val fileIndex: Int, val chunkIndex: Int, val bytes: ByteArray)

object StreamChunkCodec {
    fun encode(transferId: String, fileIndex: Int, chunkIndex: Int, bytes: ByteArray): ByteArray {
        require(bytes.size <= NXLinkProtocol.CHUNK_BODY_LIMIT) { "切片超限" }
        val out = ByteArray(NXLinkProtocol.STREAM_CHUNK_HEADER + bytes.size)
        val u = UUID.fromString(transferId)
        ByteBuffer.wrap(out, 0, NXLinkProtocol.STREAM_CHUNK_HEADER).order(ByteOrder.BIG_ENDIAN).apply {
            putLong(u.mostSignificantBits); putLong(u.leastSignificantBits); putInt(fileIndex); putInt(chunkIndex)
        }
        System.arraycopy(bytes, 0, out, NXLinkProtocol.STREAM_CHUNK_HEADER, bytes.size)
        return out
    }

    fun decode(payload: ByteArray): StreamChunkSlice {
        if (payload.size < NXLinkProtocol.STREAM_CHUNK_HEADER) throw NXProtocolException("分片头不足")
        val bb = ByteBuffer.wrap(payload, 0, NXLinkProtocol.STREAM_CHUNK_HEADER).order(ByteOrder.BIG_ENDIAN)
        val id = UUID(bb.long, bb.long).toString()
        val fi = bb.int
        val ci = bb.int
        val body = payload.copyOfRange(NXLinkProtocol.STREAM_CHUNK_HEADER, payload.size)
        if (body.size > NXLinkProtocol.CHUNK_BODY_LIMIT) throw NXProtocolException("分片超限")
        return StreamChunkSlice(id, fi, ci, body)
    }
}
