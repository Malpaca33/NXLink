package com.nxlink.app.protocol

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * T0 全局冻结协议契约（Android 侧唯一真源）。
 * 所有数值必须与 macOS 端 NXLinkProtocol.swift 逐字节一致，禁止单侧改动。
 */
object NXLinkProtocol {

    // 统一二进制帧
    const val MAGIC_0: Byte = 0x4E
    const val MAGIC_1: Byte = 0x58
    const val VERSION: Byte = 0x01
    const val HEADER_LENGTH = 8
    const val MAX_PAYLOAD = 300_000

    // 剪贴板内联上限
    const val INLINE_TEXT_LIMIT = 32_768

    // 密钥与 AEAD
    const val MASTER_KEY_BYTES = 32
    const val HANDSHAKE_NONCE_BYTES = 16
    const val SESSION_KEY_BYTES = 32
    const val AEAD_NONCE_BYTES = 12
    const val AEAD_TAG_BYTES = 16
    const val AEAD_OVERHEAD = 28
    const val SESSION_INFO = "NXLink-v1-SessionKey"
    const val AUTH_PREFIX = "AUTH:"

    // GATT / L2CAP
    const val SERVICE_UUID_STRING = "7E400001-B5A3-F393-E0A9-E50E24DCCA9E"
    const val PSM_UUID_STRING = "7E400002-B5A3-F393-E0A9-E50E24DCCA9E"
    val SERVICE_UUID: UUID = UUID.fromString(SERVICE_UUID_STRING)
    val PSM_UUID: UUID = UUID.fromString(PSM_UUID_STRING)

    // RSSI 近场滞回
    const val RSSI_ACTIVE_DBM = -65
    const val RSSI_STANDBY_DBM = -75
    const val RSSI_SMOOTHING_ALPHA = 0.3f
    const val STANDBY_HOLD_MS = 15_000L

    // 保活与轮询
    const val HEARTBEAT_INTERVAL_MS = 20_000L
    const val HEARTBEAT_TIMEOUT_MS = 60_000L
    const val CLIP_POLL_INTERVAL_MS = 350L

    // 高速流（T4 预留）
    const val STREAM_CHUNK_HEADER = 24
    const val CHUNK_BODY_LIMIT = 262_144
}

enum class FrameType(val code: Byte) {
    HELLO_AUTH(0x01),
    CLIP_INLINE(0x02),
    TRANSFER_OFFER(0x03),
    TRANSFER_DECISION(0x04),
    STREAM_CHUNK(0x05),
    STREAM_ACK(0x06),
    PING_PONG(0x07);

    val isEncrypted: Boolean get() = this != HELLO_AUTH

    companion object {
        fun of(code: Byte): FrameType? = entries.firstOrNull { it.code == code }
    }
}

class NXProtocolException(message: String) : Exception(message)

data class NXFrame(val type: FrameType, val payload: ByteArray)

/** 帧编解码：magic(2) + version(1) + type(1) + payloadLen(4, 大端) + payload */
object FrameCodec {

    fun encode(type: FrameType, payload: ByteArray): ByteArray {
        require(payload.size <= NXLinkProtocol.MAX_PAYLOAD) {
            "载荷 ${payload.size} 超过 ${NXLinkProtocol.MAX_PAYLOAD}"
        }
        val header = ByteBuffer.allocate(NXLinkProtocol.HEADER_LENGTH)
            .order(ByteOrder.BIG_ENDIAN)
        header.put(NXLinkProtocol.MAGIC_0)
        header.put(NXLinkProtocol.MAGIC_1)
        header.put(NXLinkProtocol.VERSION)
        header.put(type.code)
        header.putInt(payload.size)

        val out = ByteArray(NXLinkProtocol.HEADER_LENGTH + payload.size)
        System.arraycopy(header.array(), 0, out, 0, NXLinkProtocol.HEADER_LENGTH)
        System.arraycopy(payload, 0, out, NXLinkProtocol.HEADER_LENGTH, payload.size)
        return out
    }
}

/**
 * 流式帧解码器：处理 TCP/L2CAP 的粘包与半包。
 * 任何非法魔数 / 版本 / 帧型 / 超限长度都会抛 NXProtocolException，调用方必须立即断连。
 */
class FrameDecoder {

    private var buffer = ByteArray(16 * 1024)
    private var start = 0
    private var end = 0

    val bufferedBytes: Int get() = end - start

    fun append(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size): List<NXFrame> {
        if (length <= 0) return emptyList()
        ensureCapacity(length)
        System.arraycopy(chunk, offset, buffer, end, length)
        end += length

        val frames = ArrayList<NXFrame>()
        while (end - start >= NXLinkProtocol.HEADER_LENGTH) {
            if (buffer[start] != NXLinkProtocol.MAGIC_0 || buffer[start + 1] != NXLinkProtocol.MAGIC_1) {
                throw NXProtocolException("非法魔数，立即断连")
            }
            if (buffer[start + 2] != NXLinkProtocol.VERSION) {
                throw NXProtocolException("不支持的协议版本 ${buffer[start + 2]}")
            }
            val type = FrameType.of(buffer[start + 3])
                ?: throw NXProtocolException("未知帧类型 ${buffer[start + 3]}")

            val payloadLen = ((buffer[start + 4].toInt() and 0xFF) shl 24) or
                ((buffer[start + 5].toInt() and 0xFF) shl 16) or
                ((buffer[start + 6].toInt() and 0xFF) shl 8) or
                (buffer[start + 7].toInt() and 0xFF)

            if (payloadLen < 0 || payloadLen > NXLinkProtocol.MAX_PAYLOAD) {
                throw NXProtocolException("载荷长度 $payloadLen 超限")
            }

            val frameLength = NXLinkProtocol.HEADER_LENGTH + payloadLen
            if (end - start < frameLength) break

            val payload = buffer.copyOfRange(start + NXLinkProtocol.HEADER_LENGTH, start + frameLength)
            frames.add(NXFrame(type, payload))
            start += frameLength
        }

        if (start > 0) {
            val remaining = end - start
            if (remaining > 0) System.arraycopy(buffer, start, buffer, 0, remaining)
            start = 0
            end = remaining
        }
        return frames
    }

    fun reset() {
        start = 0
        end = 0
    }

    private fun ensureCapacity(extra: Int) {
        if (end + extra <= buffer.size) return
        var newSize = buffer.size
        while (newSize < end + extra) newSize *= 2
        buffer = buffer.copyOf(newSize)
    }
}

// MARK: - JSON 载荷模型

data class HelloAuthMessage(
    val step: Int,
    val role: String,
    val deviceId: String,
    val deviceName: String,
    val nonceB64: String?,
    val authHmacB64: String?
) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("step", step)
        json.put("role", role)
        json.put("deviceId", deviceId)
        json.put("deviceName", deviceName)
        json.put("nonceB64", nonceB64 ?: JSONObject.NULL)
        json.put("authHmacB64", authHmacB64 ?: JSONObject.NULL)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun parse(bytes: ByteArray): HelloAuthMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            return HelloAuthMessage(
                step = json.getInt("step"),
                role = json.optString("role", "android"),
                deviceId = json.optString("deviceId", ""),
                deviceName = json.optString("deviceName", ""),
                nonceB64 = if (!json.has("nonceB64") || json.isNull("nonceB64")) null else json.getString("nonceB64"),
                authHmacB64 = if (!json.has("authHmacB64") || json.isNull("authHmacB64")) null else json.getString("authHmacB64")
            )
        }
    }
}

data class ClipInlineMessage(
    val clipId: String,
    val mimeType: String,
    val sha256Hex: String,
    val timestampMs: Long,
    val text: String
) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("clipId", clipId)
        json.put("mimeType", mimeType)
        json.put("sha256Hex", sha256Hex)
        json.put("timestampMs", timestampMs)
        json.put("text", text)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun verifyIntegrity(): Boolean =
        CryptoEngine.sha256Hex(text.toByteArray(Charsets.UTF_8)) == sha256Hex

    companion object {
        fun create(text: String): ClipInlineMessage {
            val raw = text.toByteArray(Charsets.UTF_8)
            require(raw.size <= NXLinkProtocol.INLINE_TEXT_LIMIT) {
                "文本 ${raw.size} 字节超过内联上限"
            }
            return ClipInlineMessage(
                clipId = UUID.randomUUID().toString(),
                mimeType = "text/plain",
                sha256Hex = CryptoEngine.sha256Hex(raw),
                timestampMs = System.currentTimeMillis(),
                text = text
            )
        }

        fun parse(bytes: ByteArray): ClipInlineMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            return ClipInlineMessage(
                clipId = json.getString("clipId"),
                mimeType = json.optString("mimeType", "text/plain"),
                sha256Hex = json.getString("sha256Hex"),
                timestampMs = json.optLong("timestampMs", 0L),
                text = json.getString("text")
            )
        }
    }
}

data class PingPongMessage(val ping: Boolean, val ts: Long) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("ping", ping)
        json.put("ts", ts)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun parse(bytes: ByteArray): PingPongMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            return PingPongMessage(
                ping = json.optBoolean("ping", true),
                ts = json.optLong("ts", 0L)
            )
        }
    }
}

data class TransferFileDescriptor(
    val fileIndex: Int,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256Hex: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fileIndex", fileIndex)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("sizeBytes", sizeBytes)
        put("sha256Hex", sha256Hex)
    }

    companion object {
        fun parse(json: JSONObject) = TransferFileDescriptor(
            fileIndex = json.getInt("fileIndex"),
            fileName = json.getString("fileName"),
            mimeType = json.optString("mimeType", "application/octet-stream"),
            sizeBytes = json.getLong("sizeBytes"),
            sha256Hex = json.getString("sha256Hex")
        )
    }
}

data class TransferOfferMessage(
    val transferId: String,
    val kind: String,
    val autoAccept: Boolean,
    val tcpPort: Int,
    val lanIps: List<String>,
    val vpnIps: List<String>,
    val files: List<TransferFileDescriptor>
) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("transferId", transferId)
        json.put("kind", kind)
        json.put("autoAccept", autoAccept)
        json.put("tcpPort", tcpPort)
        json.put("lanIps", org.json.JSONArray(lanIps))
        json.put("vpnIps", org.json.JSONArray(vpnIps))
        json.put("files", org.json.JSONArray(files.map { it.toJson() }))
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun parse(bytes: ByteArray): TransferOfferMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            val files = json.getJSONArray("files")
            return TransferOfferMessage(
                transferId = json.getString("transferId"),
                kind = json.getString("kind"),
                autoAccept = json.optBoolean("autoAccept", false),
                tcpPort = json.getInt("tcpPort"),
                lanIps = json.optJSONArray("lanIps").toStringList(),
                vpnIps = json.optJSONArray("vpnIps").toStringList(),
                files = (0 until files.length()).map { TransferFileDescriptor.parse(files.getJSONObject(it)) }
            )
        }
    }
}

data class TransferDecisionMessage(
    val transferId: String,
    val accepted: Boolean,
    val reason: String?
) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("transferId", transferId)
        json.put("accepted", accepted)
        json.put("reason", reason ?: JSONObject.NULL)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun parse(bytes: ByteArray): TransferDecisionMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            return TransferDecisionMessage(
                transferId = json.getString("transferId"),
                accepted = json.getBoolean("accepted"),
                reason = if (!json.has("reason") || json.isNull("reason")) null else json.getString("reason")
            )
        }
    }
}

data class StreamAckMessage(
    val transferId: String,
    val fileIndex: Int,
    val verified: Boolean,
    val error: String?
) {

    fun toJsonBytes(): ByteArray {
        val json = JSONObject()
        json.put("transferId", transferId)
        json.put("fileIndex", fileIndex)
        json.put("verified", verified)
        json.put("error", error ?: JSONObject.NULL)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun parse(bytes: ByteArray): StreamAckMessage {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            return StreamAckMessage(
                transferId = json.getString("transferId"),
                fileIndex = json.getInt("fileIndex"),
                verified = json.getBoolean("verified"),
                error = if (!json.has("error") || json.isNull("error")) null else json.getString("error")
            )
        }
    }
}

data class StreamChunkSlice(
    val transferId: String,
    val fileIndex: Int,
    val chunkIndex: Int,
    val bytes: ByteArray
)

/** STREAM_CHUNK 明文布局：uuid(16) + fileIndex(4 BE) + chunkIndex(4 BE) + 切片 */
object StreamChunkCodec {

    fun encode(transferId: String, fileIndex: Int, chunkIndex: Int, bytes: ByteArray): ByteArray {
        require(bytes.size <= NXLinkProtocol.CHUNK_BODY_LIMIT) {
            "切片 ${bytes.size} 超过 ${NXLinkProtocol.CHUNK_BODY_LIMIT}"
        }
        val out = ByteArray(NXLinkProtocol.STREAM_CHUNK_HEADER + bytes.size)
        System.arraycopy(uuidBytes(transferId), 0, out, 0, 16)
        ByteBuffer.wrap(out, 16, 8).order(ByteOrder.BIG_ENDIAN).use { bb ->
            bb.putInt(fileIndex)
            bb.putInt(chunkIndex)
        }
        System.arraycopy(bytes, 0, out, NXLinkProtocol.STREAM_CHUNK_HEADER, bytes.size)
        return out
    }

    fun decode(payload: ByteArray): StreamChunkSlice {
        if (payload.size < NXLinkProtocol.STREAM_CHUNK_HEADER) {
            throw NXProtocolException("STREAM_CHUNK 明文不足 24 字节")
        }
        val bb = ByteBuffer.wrap(payload, 0, NXLinkProtocol.STREAM_CHUNK_HEADER)
            .order(ByteOrder.BIG_ENDIAN)
        val uuidBytes = ByteArray(16).also { bb.get(it) }
        val fileIndex = bb.int
        val chunkIndex = bb.int
        val body = payload.copyOfRange(NXLinkProtocol.STREAM_CHUNK_HEADER, payload.size)
        if (body.size > NXLinkProtocol.CHUNK_BODY_LIMIT) {
            throw NXProtocolException("STREAM_CHUNK 数据段 ${body.size} 超限")
        }
        return StreamChunkSlice(uuidString(uuidBytes), fileIndex, chunkIndex, body)
    }

    private fun uuidBytes(id: String): ByteArray {
        val uuid = UUID.fromString(id)
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
            putLong(uuid.mostSignificantBits)
            putLong(uuid.leastSignificantBits)
        }.array()
    }

    private fun uuidString(bytes: ByteArray): String {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return UUID(bb.long, bb.long).toString()
    }
}

private fun org.json.JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).map { optString(it, "") }
}

private inline fun <T> ByteBuffer.use(block: (ByteBuffer) -> T): T = block(this)
