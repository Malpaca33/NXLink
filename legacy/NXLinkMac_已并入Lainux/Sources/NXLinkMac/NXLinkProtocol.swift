import Foundation
import CoreBluetooth

// MARK: - 线程安全日志
//
// 菜单栏 App 的日志同时会来自主线程（剪贴板轮询）、CoreBluetooth 队列与
// L2CAP 独立 RunLoop 线程，因此输出必须串行化，避免交错半行。
enum NXLog {

    private static let writeLock = NSLock()

    private static func timestamp() -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "HH:mm:ss.SSS"
        return formatter.string(from: Date())
    }

    private static func emit(_ level: String, _ tag: String, _ message: String) {
        let line = "[\(timestamp())] [\(level)] [\(tag)] \(message)\n"
        guard let data = line.data(using: .utf8) else { return }
        writeLock.lock()
        defer { writeLock.unlock() }
        FileHandle.standardOutput.write(data)
    }

    static func info(_ tag: String, _ message: String) {
        emit("INFO", tag, message)
    }

    static func warn(_ tag: String, _ message: String) {
        emit("WARN", tag, message)
    }

    static func error(_ tag: String, _ message: String) {
        emit("ERROR", tag, message)
    }
}

// MARK: - T0 全局冻结协议常量
//
// 本枚举是双端字节级契约的唯一真源，任何数值不得在单侧擅自更改。
enum NXLinkProtocol {

    // —— 统一二进制帧 ——
    static let magicFirstByte: UInt8 = 0x4E            // 'N'
    static let magicSecondByte: UInt8 = 0x58           // 'X'
    static let protocolVersion: UInt8 = 0x01
    static let headerLength: Int = 8
    static let maxPayloadLength: UInt32 = 300_000      // 超限立即断连，防内存耗尽

    // —— 近场门控（Android 侧执行，Mac 侧仅作为契约文档保留） ——
    static let rssiActiveThreshold: Int = -65
    static let rssiStandbyThreshold: Int = -75
    static let rssiStandbyHoldSeconds: TimeInterval = 15
    static let clipPollInterval: TimeInterval = 0.350
    static let inlineTextLimit: Int = 32_768

    // —— 密钥与 AEAD ——
    static let masterKeyByteCount: Int = 32
    static let handshakeNonceByteCount: Int = 16
    static let sessionKeyByteCount: Int = 32
    static let aeadNonceByteCount: Int = 12
    static let aeadTagByteCount: Int = 16
    static let aeadOverhead: Int = 28                  // 12 + 16
    static let sessionKeyInfo: String = "NXLink-v1-SessionKey"
    static let authHmacPrefix: String = "AUTH:"

    // —— GATT / L2CAP ——
    static let serviceUUIDString: String = "7E400001-B5A3-F393-E0A9-E50E24DCCA9E"
    static let psmCharacteristicUUIDString: String = "7E400002-B5A3-F393-E0A9-E50E24DCCA9E"
    // 用计算属性而非 static let：CBUUID 不是 Sendable，静态存储会被 Swift 6 拒绝。
    static var serviceUUID: CBUUID { CBUUID(string: serviceUUIDString) }
    static var psmCharacteristicUUID: CBUUID { CBUUID(string: psmCharacteristicUUIDString) }

    // —— 保活与高速流（T4 复用） ——
    static let heartbeatInterval: TimeInterval = 20
    static let heartbeatTimeout: TimeInterval = 60
    static let streamChunkHeaderLength: Int = 24
    static let streamChunkBodyLimit: Int = 262_144
    static let happyEyeballsDelay: TimeInterval = 0.300

    // —— 读缓冲 ——
    static let readBufferSize: Int = 65_536
}

// MARK: - 帧类型
enum NXFrameType: UInt8, CaseIterable, Sendable {

    case helloAuth = 0x01
    case clipInline = 0x02
    case transferOffer = 0x03
    case transferDecision = 0x04
    case streamChunk = 0x05
    case streamAck = 0x06
    case pingPong = 0x07

    /// HELLO_AUTH 是唯一的明文帧，其余载荷一律 ChaCha20-Poly1305 加密。
    var isEncrypted: Bool {
        self != .helloAuth
    }

    var displayName: String {
        switch self {
        case .helloAuth: return "HELLO_AUTH"
        case .clipInline: return "CLIP_INLINE"
        case .transferOffer: return "TRANSFER_OFFER"
        case .transferDecision: return "TRANSFER_DECISION"
        case .streamChunk: return "STREAM_CHUNK"
        case .streamAck: return "STREAM_ACK"
        case .pingPong: return "PING_PONG"
        }
    }
}

// MARK: - 协议错误
enum NXProtocolError: LocalizedError, Equatable {

    case invalidMagic(UInt8, UInt8)
    case unsupportedVersion(UInt8)
    case unknownFrameType(UInt8)
    case truncatedHeader(Int)
    case payloadTooLarge(UInt32)
    case handshakeNotCompleted
    case unexpectedHandshakeStep(expected: String, actual: Int)
    case invalidHandshakePayload(String)
    case authenticationFailed(String)
    case clipboardIntegrityMismatch(expected: String, actual: String)
    case chunkTooLarge(Int)
    case malformedChunk(Int)
    case encodingFailed(String)
    case decodingFailed(String)

    var errorDescription: String? {
        switch self {
        case let .invalidMagic(a, b):
            return String(format: "非法魔数 0x%02X 0x%02X，已按契约断连", a, b)
        case let .unsupportedVersion(v):
            return String(format: "不支持的协议版本 0x%02X", v)
        case let .unknownFrameType(raw):
            return String(format: "未知帧类型 0x%02X", raw)
        case let .truncatedHeader(count):
            return "帧头不完整：仅 \(count) 字节，需要 8 字节"
        case let .payloadTooLarge(length):
            return "载荷长度 \(length) 超过 \(NXLinkProtocol.maxPayloadLength) 上限"
        case .handshakeNotCompleted:
            return "握手未完成，拒绝收发加密帧"
        case let .unexpectedHandshakeStep(expected, actual):
            return "握手步骤错乱：期望 \(expected)，收到 step=\(actual)"
        case let .invalidHandshakePayload(detail):
            return "HELLO_AUTH 载荷非法：\(detail)"
        case let .authenticationFailed(detail):
            return "双向鉴别失败：\(detail)"
        case let .clipboardIntegrityMismatch(expected, actual):
            return "剪贴板 SHA-256 校验不一致：期望 \(expected)，实际 \(actual)"
        case let .chunkTooLarge(size):
            return "STREAM_CHUNK 数据段 \(size) 字节超过 \(NXLinkProtocol.streamChunkBodyLimit) 上限"
        case let .malformedChunk(size):
            return "STREAM_CHUNK 明文长度 \(size) 字节不足 24 字节头部"
        case let .encodingFailed(detail):
            return "JSON 编码失败：\(detail)"
        case let .decodingFailed(detail):
            return "JSON 解码失败：\(detail)"
        }
    }
}

// MARK: - 帧头与帧
struct NXFrameHeader: Sendable {

    let version: UInt8
    let type: NXFrameType
    let payloadLength: UInt32
}

enum NXFrameParser {

    /// 解析 8 字节帧头（大端 payloadLen）。任何非法字段都抛错，调用方必须立即断连。
    static func parseHeader(_ data: Data) throws -> NXFrameHeader {
        guard data.count >= NXLinkProtocol.headerLength else {
            throw NXProtocolError.truncatedHeader(data.count)
        }
        let base = data.startIndex
        let magic0 = data[base]
        let magic1 = data[base + 1]
        guard magic0 == NXLinkProtocol.magicFirstByte,
              magic1 == NXLinkProtocol.magicSecondByte else {
            throw NXProtocolError.invalidMagic(magic0, magic1)
        }
        let version = data[base + 2]
        guard version == NXLinkProtocol.protocolVersion else {
            throw NXProtocolError.unsupportedVersion(version)
        }
        let rawType = data[base + 3]
        guard let type = NXFrameType(rawValue: rawType) else {
            throw NXProtocolError.unknownFrameType(rawType)
        }
        let length = (UInt32(data[base + 4]) << 24)
            | (UInt32(data[base + 5]) << 16)
            | (UInt32(data[base + 6]) << 8)
            | UInt32(data[base + 7])
        guard length <= NXLinkProtocol.maxPayloadLength else {
            throw NXProtocolError.payloadTooLarge(length)
        }
        return NXFrameHeader(version: version, type: type, payloadLength: length)
    }
}

struct NXFrame: Sendable {

    let type: NXFrameType
    let payload: Data

    var byteCount: Int {
        NXLinkProtocol.headerLength + payload.count
    }

    /// 序列化为 `magic(2) + version(1) + type(1) + payloadLen(4, BE) + payload`。
    func encoded() throws -> Data {
        guard payload.count <= Int(NXLinkProtocol.maxPayloadLength) else {
            throw NXProtocolError.payloadTooLarge(UInt32(payload.count))
        }
        var out = Data(capacity: byteCount)
        out.append(NXLinkProtocol.magicFirstByte)
        out.append(NXLinkProtocol.magicSecondByte)
        out.append(NXLinkProtocol.protocolVersion)
        out.append(type.rawValue)
        var bigEndianLength = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &bigEndianLength) { raw in
            out.append(contentsOf: raw)
        }
        out.append(payload)
        return out
    }
}

// MARK: - JSON 编解码
enum NXJSON {

    static func encode<T: Encodable>(_ value: T) throws -> Data {
        do {
            return try JSONEncoder().encode(value)
        } catch {
            throw NXProtocolError.encodingFailed(String(describing: error))
        }
    }

    static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        do {
            return try JSONDecoder().decode(type, from: data)
        } catch {
            throw NXProtocolError.decodingFailed(String(describing: error))
        }
    }
}

// MARK: - 设备角色
enum NXDeviceRole: String, Codable, Sendable {
    case mac
    case android
}

// MARK: - 0x01 HELLO_AUTH
//
// step 1：发起方（L2CAP 下为 Android）发出，authHmacB64 = null，带自身 16 字节 nonce。
// step 2：被动方（Mac）生成自身 16 字节 nonce，派生 sessionKey，回传 nonceB64 + authHmacB64。
// step 3：发起方仅回传自己算出的 authHmacB64，握手完成。
//
// 编码时 step 1 的 authHmacB64 必须显式序列化为 JSON `null`（不是省略键），
// 因此这里手写 encode(to:)，不能用合成的 Codable。
struct HelloAuthMessage: Codable, Sendable, Equatable {

    var step: Int
    var role: NXDeviceRole
    var deviceId: String
    var deviceName: String
    var nonceB64: String?
    var authHmacB64: String?

    enum CodingKeys: String, CodingKey {
        case step
        case role
        case deviceId
        case deviceName
        case nonceB64
        case authHmacB64
    }

    init(
        step: Int,
        role: NXDeviceRole,
        deviceId: String,
        deviceName: String,
        nonceB64: String? = nil,
        authHmacB64: String? = nil
    ) {
        self.step = step
        self.role = role
        self.deviceId = deviceId
        self.deviceName = deviceName
        self.nonceB64 = nonceB64
        self.authHmacB64 = authHmacB64
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        step = try container.decode(Int.self, forKey: .step)
        role = try container.decode(NXDeviceRole.self, forKey: .role)
        deviceId = try container.decode(String.self, forKey: .deviceId)
        // step 3 只要求回传 authHmacB64，deviceName 允许缺省。
        deviceName = try container.decodeIfPresent(String.self, forKey: .deviceName) ?? ""
        nonceB64 = try container.decodeIfPresent(String.self, forKey: .nonceB64)
        authHmacB64 = try container.decodeIfPresent(String.self, forKey: .authHmacB64)
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(step, forKey: .step)
        try container.encode(role, forKey: .role)
        try container.encode(deviceId, forKey: .deviceId)
        try container.encode(deviceName, forKey: .deviceName)
        if let nonceB64 {
            try container.encode(nonceB64, forKey: .nonceB64)
        } else {
            try container.encodeNil(forKey: .nonceB64)
        }
        if let authHmacB64 {
            try container.encode(authHmacB64, forKey: .authHmacB64)
        } else {
            try container.encodeNil(forKey: .authHmacB64)
        }
    }

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x02 CLIP_INLINE
struct ClipInlineMessage: Codable, Sendable, Equatable {

    var clipId: String
    var mimeType: String
    var sha256Hex: String
    var timestampMs: Int64
    var text: String

    var textBytes: Data {
        Data(text.utf8)
    }

    init(text: String, mimeType: String = "text/plain") throws {
        let raw = Data(text.utf8)
        guard raw.count <= NXLinkProtocol.inlineTextLimit else {
            throw NXProtocolError.payloadTooLarge(UInt32(raw.count))
        }
        self.clipId = UUID().uuidString.lowercased()
        self.mimeType = mimeType
        self.sha256Hex = CryptoEngine.sha256Hex(raw)
        self.timestampMs = NXTime.nowMs
        self.text = text
    }

    init(clipId: String, mimeType: String, sha256Hex: String, timestampMs: Int64, text: String) {
        self.clipId = clipId
        self.mimeType = mimeType
        self.sha256Hex = sha256Hex
        self.timestampMs = timestampMs
        self.text = text
    }

    /// 收到的文本必须与声明的小写 SHA-256 完全一致，否则视为不可信内容。
    func verifyIntegrity() -> Bool {
        CryptoEngine.sha256Hex(textBytes) == sha256Hex
    }

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x03 TRANSFER_OFFER
enum NXTransferKind: String, Codable, Sendable {
    case clipboardImage = "clipboard_image"
    case airdropFiles = "airdrop_files"
}

struct TransferFileDescriptor: Codable, Sendable, Equatable {

    var fileIndex: Int
    var fileName: String
    var mimeType: String
    var sizeBytes: Int64
    var sha256Hex: String
}

struct TransferOfferMessage: Codable, Sendable, Equatable {

    var transferId: String
    var kind: NXTransferKind
    var autoAccept: Bool
    var tcpPort: Int
    var lanIps: [String]
    var vpnIps: [String]
    var files: [TransferFileDescriptor]

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x04 TRANSFER_DECISION
struct TransferDecisionMessage: Codable, Sendable, Equatable {

    var transferId: String
    var accepted: Bool
    var reason: String?

    enum CodingKeys: String, CodingKey {
        case transferId
        case accepted
        case reason
    }

    init(transferId: String, accepted: Bool, reason: String? = nil) {
        self.transferId = transferId
        self.accepted = accepted
        self.reason = reason
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decode(String.self, forKey: .transferId)
        accepted = try container.decode(Bool.self, forKey: .accepted)
        reason = try container.decodeIfPresent(String.self, forKey: .reason)
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(transferId, forKey: .transferId)
        try container.encode(accepted, forKey: .accepted)
        if let reason {
            try container.encode(reason, forKey: .reason)
        } else {
            try container.encodeNil(forKey: .reason)
        }
    }

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x06 STREAM_ACK
struct StreamAckMessage: Codable, Sendable, Equatable {

    var transferId: String
    var fileIndex: Int
    var verified: Bool
    var error: String?

    enum CodingKeys: String, CodingKey {
        case transferId
        case fileIndex
        case verified
        case error
    }

    init(transferId: String, fileIndex: Int, verified: Bool, error: String? = nil) {
        self.transferId = transferId
        self.fileIndex = fileIndex
        self.verified = verified
        self.error = error
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        transferId = try container.decode(String.self, forKey: .transferId)
        fileIndex = try container.decode(Int.self, forKey: .fileIndex)
        verified = try container.decode(Bool.self, forKey: .verified)
        error = try container.decodeIfPresent(String.self, forKey: .error)
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(transferId, forKey: .transferId)
        try container.encode(fileIndex, forKey: .fileIndex)
        try container.encode(verified, forKey: .verified)
        if let error {
            try container.encode(error, forKey: .error)
        } else {
            try container.encodeNil(forKey: .error)
        }
    }

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x07 PING_PONG
struct PingPongMessage: Codable, Sendable, Equatable {

    var ping: Bool
    var ts: Int64

    init(ping: Bool, ts: Int64 = NXTime.nowMs) {
        self.ping = ping
        self.ts = ts
    }

    func encodedData() throws -> Data {
        try NXJSON.encode(self)
    }
}

// MARK: - 0x05 STREAM_CHUNK 明文布局
//
//   0..15   transferId 原始 16 字节 UUID
//   16..19  fileIndex  UInt32 Big-Endian
//   20..23  chunkIndex UInt32 Big-Endian
//   24..   文件原始切片（≤ 262144 字节）
struct NXStreamChunkSlice: Sendable {

    let transferId: String
    let fileIndex: UInt32
    let chunkIndex: UInt32
    let bytes: Data
}

enum NXStreamChunkCodec {

    static func encode(
        transferId: String,
        fileIndex: UInt32,
        chunkIndex: UInt32,
        bytes: Data
    ) throws -> Data {
        guard bytes.count <= NXLinkProtocol.streamChunkBodyLimit else {
            throw NXProtocolError.chunkTooLarge(bytes.count)
        }
        let uuidBytes = try NXUUIDCodec.bytes(from: transferId)
        var out = Data(capacity: NXLinkProtocol.streamChunkHeaderLength + bytes.count)
        out.append(uuidBytes)
        var beFileIndex = fileIndex.bigEndian
        withUnsafeBytes(of: &beFileIndex) { out.append(contentsOf: $0) }
        var beChunkIndex = chunkIndex.bigEndian
        withUnsafeBytes(of: &beChunkIndex) { out.append(contentsOf: $0) }
        out.append(bytes)
        return out
    }

    static func decode(payload: Data) throws -> NXStreamChunkSlice {
        guard payload.count >= NXLinkProtocol.streamChunkHeaderLength else {
            throw NXProtocolError.malformedChunk(payload.count)
        }
        let base = payload.startIndex
        let uuidData = Data(payload[base ..< (base + 16)])
        let transferId = try NXUUIDCodec.string(from: uuidData)
        let fileIndex = (UInt32(payload[base + 16]) << 24)
            | (UInt32(payload[base + 17]) << 16)
            | (UInt32(payload[base + 18]) << 8)
            | UInt32(payload[base + 19])
        let chunkIndex = (UInt32(payload[base + 20]) << 24)
            | (UInt32(payload[base + 21]) << 16)
            | (UInt32(payload[base + 22]) << 8)
            | UInt32(payload[base + 23])
        let body = Data(payload[(base + NXLinkProtocol.streamChunkHeaderLength) ..< payload.endIndex])
        guard body.count <= NXLinkProtocol.streamChunkBodyLimit else {
            throw NXProtocolError.chunkTooLarge(body.count)
        }
        return NXStreamChunkSlice(
            transferId: transferId,
            fileIndex: fileIndex,
            chunkIndex: chunkIndex,
            bytes: body
        )
    }
}

// MARK: - UUID 原始 16 字节编解码
enum NXUUIDCodec {

    static func bytes(from uuidString: String) throws -> Data {
        guard let uuid = UUID(uuidString: uuidString) else {
            throw NXProtocolError.invalidHandshakePayload("非法 UUID 字符串：\(uuidString)")
        }
        return withUnsafeBytes(of: uuid.uuid) { Data($0) }
    }

    static func string(from bytes: Data) throws -> String {
        guard bytes.count == 16 else {
            throw NXProtocolError.invalidHandshakePayload("UUID 需要 16 字节，实际 \(bytes.count)")
        }
        let raw = [UInt8](bytes)
        let uuid = NSUUID(uuidBytes: raw)
        return uuid.uuidString.lowercased()
    }
}

// MARK: - 时钟
enum NXTime {

    static var nowMs: Int64 {
        Int64((Date().timeIntervalSince1970 * 1000).rounded())
    }
}
