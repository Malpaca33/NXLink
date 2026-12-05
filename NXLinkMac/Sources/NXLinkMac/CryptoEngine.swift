import Foundation
import CryptoKit
import Security

// MARK: - 加密错误
enum CryptoEngineError: LocalizedError, Equatable {

    case invalidMasterKeyLength(Int)
    case invalidHandshakeNonce(label: String, length: Int)
    case malformedCiphertext(Int)
    case authenticationFailure
    case randomnessFailure(Int32)
    case payloadTooLarge(Int, limit: Int)
    case invalidBase64(String)

    var errorDescription: String? {
        switch self {
        case let .invalidMasterKeyLength(length):
            return "masterKey 必须是 32 字节，实际 \(length)"
        case let .invalidHandshakeNonce(label, length):
            return "\(label) 必须是 16 字节，实际 \(length)"
        case let .malformedCiphertext(length):
            return "密文长度 \(length) 不足 28 字节（12 Nonce + 16 Tag）"
        case .authenticationFailure:
            return "ChaCha20-Poly1305 认证标签校验失败，密文被篡改或会话密钥不匹配"
        case let .randomnessFailure(status):
            return "安全随机数生成失败，SecRandomCopyBytes status=\(status)"
        case let .payloadTooLarge(size, limit):
            return "密文 \(size) 字节超过帧载荷上限 \(limit)"
        case let .invalidBase64(value):
            return "Base64 解码失败：\(value)"
        }
    }
}

// MARK: - 密码学引擎
//
// 与 Kotlin 端逐字节对齐的唯一点：
//   HKDF-SHA256(ikm = masterKey, salt = macNonce(16) || androidNonce(16),
//               info = "NXLink-v1-SessionKey", L = 32)
//   ChaCha20-Poly1305 组合布局 = nonce(12) + ciphertext(N) + tag(16)
enum CryptoEngine {

    // MARK: 随机数

    static func secureRandomBytes(count: Int) throws -> Data {
        guard count > 0 else { return Data() }
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        guard status == errSecSuccess else {
            throw CryptoEngineError.randomnessFailure(status)
        }
        return Data(bytes)
    }

    // MARK: MasterKey

    static func generateMasterKey() throws -> Data {
        try secureRandomBytes(count: NXLinkProtocol.masterKeyByteCount)
    }

    static func masterKeyBase64(from key: Data) throws -> String {
        guard key.count == NXLinkProtocol.masterKeyByteCount else {
            throw CryptoEngineError.invalidMasterKeyLength(key.count)
        }
        return key.base64EncodedString()
    }

    static func masterKey(fromBase64 string: String) throws -> Data {
        let trimmed = string.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = Data(base64Encoded: trimmed),
              data.count == NXLinkProtocol.masterKeyByteCount else {
            throw CryptoEngineError.invalidBase64(string)
        }
        return data
    }

    static func isSessionKeyPresent(_ key: SymmetricKey) -> Bool {
        sessionKeyBytes(key).count == NXLinkProtocol.sessionKeyByteCount
    }

    static func sessionKeyBytes(_ key: SymmetricKey) -> Data {
        key.withUnsafeBytes { Data($0) }
    }

    // MARK: HKDF-SHA256（RFC 5869）

    /// salt 严格按 Mac 16 字节在前、Android 16 字节在后拼接为 32 字节。
    static func deriveSessionKey(
        masterKey: Data,
        macNonce: Data,
        androidNonce: Data
    ) throws -> SymmetricKey {
        guard masterKey.count == NXLinkProtocol.masterKeyByteCount else {
            throw CryptoEngineError.invalidMasterKeyLength(masterKey.count)
        }
        guard macNonce.count == NXLinkProtocol.handshakeNonceByteCount else {
            throw CryptoEngineError.invalidHandshakeNonce(label: "macNonce", length: macNonce.count)
        }
        guard androidNonce.count == NXLinkProtocol.handshakeNonceByteCount else {
            throw CryptoEngineError.invalidHandshakeNonce(label: "androidNonce", length: androidNonce.count)
        }
        var salt = Data(capacity: 2 * NXLinkProtocol.handshakeNonceByteCount)
        salt.append(macNonce)
        salt.append(androidNonce)
        let info = Data(NXLinkProtocol.sessionKeyInfo.utf8)

        return HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: masterKey),
            salt: salt,
            info: info,
            outputByteCount: NXLinkProtocol.sessionKeyByteCount
        )
    }

    /// 供自检使用的手写 RFC 5869 实现，用于交叉验证 CryptoKit 的 HKDF 输出。
    static func manualHKDF(ikm: Data, salt: Data, info: Data, outputByteCount: Int) -> Data {
        let prk = Data(HMAC<SHA256>.authenticationCode(for: ikm, using: SymmetricKey(data: salt)))
        var output = Data()
        var block = Data()
        var counter: UInt8 = 1
        while output.count < outputByteCount {
            var message = Data()
            message.append(block)
            message.append(info)
            message.append(counter)
            block = Data(HMAC<SHA256>.authenticationCode(for: message, using: SymmetricKey(data: prk)))
            output.append(block)
            counter = counter &+ 1
        }
        return output.prefix(outputByteCount)
    }

    // MARK: 双向鉴别 HMAC

    static func authHmac(sessionKey: SymmetricKey, peerDeviceId: String) -> Data {
        let message = Data((NXLinkProtocol.authHmacPrefix + peerDeviceId).utf8)
        return Data(HMAC<SHA256>.authenticationCode(for: message, using: sessionKey))
    }

    static func authHmacBase64(sessionKey: SymmetricKey, peerDeviceId: String) -> String {
        authHmac(sessionKey: sessionKey, peerDeviceId: peerDeviceId).base64EncodedString()
    }

    /// 定长常量时间比较，拒绝长度不一致与逐字节提前返回。
    static func constantTimeEquals(_ lhs: Data, _ rhs: Data) -> Bool {
        guard lhs.count == rhs.count else { return false }
        var difference: UInt8 = 0
        var left = [UInt8](lhs)
        var right = [UInt8](rhs)
        for index in 0 ..< left.count {
            difference |= left[index] ^ right[index]
        }
        // 清零敏感中间态，避免被编译器优化掉 while 不影响语义
        for index in 0 ..< left.count {
            left[index] = 0
            right[index] = 0
        }
        return difference == 0
    }

    static func verify(authHmacBase64 expected: String, against received: String) -> Bool {
        guard let expectedData = Data(base64Encoded: expected),
              let receivedData = Data(base64Encoded: received) else {
            return false
        }
        return constantTimeEquals(expectedData, receivedData)
    }

    // MARK: SHA-256

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", Int($0)) }.joined()
    }

    // MARK: ChaCha20-Poly1305
    //
    // 统一布局：[12 Bytes Nonce][N Bytes Ciphertext][16 Bytes Tag]
    // CryptoKit 的 .combined 恰好就是该布局，这里仍然显式拼接，保证契约不依赖实现细节。
    static func seal(_ plaintext: Data, using key: SymmetricKey) throws -> Data {
        let nonceData = try secureRandomBytes(count: NXLinkProtocol.aeadNonceByteCount)
        let nonce = try ChaChaPoly.Nonce(data: nonceData)
        let box = try ChaChaPoly.seal(
            plaintext,
            using: key,
            nonce: nonce,
            authenticating: Data()
        )
        var combined = Data(capacity: plaintext.count + NXLinkProtocol.aeadOverhead)
        combined.append(nonceData)
        combined.append(box.ciphertext)
        combined.append(box.tag)
        return combined
    }

    static func open(_ combined: Data, using key: SymmetricKey) throws -> Data {
        guard combined.count >= NXLinkProtocol.aeadOverhead else {
            throw CryptoEngineError.malformedCiphertext(combined.count)
        }
        let base = combined.startIndex
        let nonceData = Data(combined[base ..< (base + NXLinkProtocol.aeadNonceByteCount)])
        let tagData = Data(combined[(combined.endIndex - NXLinkProtocol.aeadTagByteCount) ..< combined.endIndex])
        let ciphertext = Data(combined[(base + NXLinkProtocol.aeadNonceByteCount) ..< (combined.endIndex - NXLinkProtocol.aeadTagByteCount)])
        let nonce = try ChaChaPoly.Nonce(data: nonceData)
        let box = try ChaChaPoly.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tagData)
        do {
            return try ChaChaPoly.open(box, using: key, authenticating: Data())
        } catch {
            throw CryptoEngineError.authenticationFailure
        }
    }

    // MARK: 帧级封包

    static func sealFrame(_ frame: NXFrame, using key: SymmetricKey) throws -> Data {
        guard frame.type.isEncrypted else {
            return try frame.encoded()
        }
        let sealed = try seal(frame.payload, using: key)
        guard sealed.count <= Int(NXLinkProtocol.maxPayloadLength) else {
            throw CryptoEngineError.payloadTooLarge(sealed.count, limit: Int(NXLinkProtocol.maxPayloadLength))
        }
        return try NXFrame(type: frame.type, payload: sealed).encoded()
    }

    static func openFrame(_ frame: NXFrame, using key: SymmetricKey) throws -> Data {
        guard frame.type.isEncrypted else {
            return frame.payload
        }
        return try open(frame.payload, using: key)
    }
}

// MARK: - 流式帧解码缓冲区（粘包 / 半包）
//
// L2CAP 与 TCP 共用。append() 返回本次可完整解析出的帧，残余半包保留在 pending 中
// 等待下一次 append。任何非法魔数 / 版本 / 帧型 / 超限长度都会抛错，调用方必须断连。
final class FrameStreamDecoder: @unchecked Sendable {

    private let lock = NSLock()
    private var pending = Data()
    private var receivedBytes: UInt64 = 0
    private var decodedFrames: UInt64 = 0

    var bufferedByteCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return pending.count
    }

    var totalBytesReceived: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return receivedBytes
    }

    var totalFramesDecoded: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return decodedFrames
    }

    func append(_ chunk: Data) throws -> [NXFrame] {
        guard !chunk.isEmpty else { return [] }

        lock.lock()
        defer { lock.unlock() }

        pending.append(chunk)
        receivedBytes &+= UInt64(chunk.count)

        var frames: [NXFrame] = []
        var consumed = 0
        let total = pending.count
        let start = pending.startIndex

        while total - consumed >= NXLinkProtocol.headerLength {
            let headerEnd = start + consumed + NXLinkProtocol.headerLength
            let header = try NXFrameParser.parseHeader(pending[(start + consumed) ..< headerEnd])
            let frameLength = NXLinkProtocol.headerLength + Int(header.payloadLength)
            guard total - consumed >= frameLength else { break }

            let frameEnd = start + consumed + frameLength
            let payload = Data(pending[headerEnd ..< frameEnd])
            frames.append(NXFrame(type: header.type, payload: payload))
            consumed += frameLength
        }

        if consumed > 0 {
            pending.removeSubrange(start ..< (start + consumed))
            decodedFrames &+= UInt64(frames.count)
        }
        return frames
    }

    /// 连接重建时必须清空，防止上一会话的字节污染新会话。
    func reset() {
        lock.lock()
        pending.removeAll(keepingCapacity: false)
        lock.unlock()
    }
}

// MARK: - 协议自检（--self-test）
//
// 不依赖手机即可验证字节级契约：HKDF 与手写 RFC 5869 交叉验证、
// AEAD 布局与篡改检测、粘包/半包重组、JSON 字段与 null 语义、STREAM_CHUNK 布局。
enum NXProtocolSelfTest {

    static func run() -> Bool {
        var passed = 0
        var failed = 0

        func check(_ name: String, _ condition: @autoclosure () -> Bool) {
            if condition() {
                passed += 1
                print("  [PASS] \(name)")
            } else {
                failed += 1
                print("  [FAIL] \(name)")
            }
        }

        func checkThrows(_ name: String, _ body: () throws -> Void) {
            do {
                try body()
                failed += 1
                print("  [FAIL] \(name)（本应抛错但没有）")
            } catch {
                passed += 1
                print("  [PASS] \(name)（抛错：\(error.localizedDescription)）")
            }
        }

        print("NXLink v1 · 协议字节层自检")

        // 1. HKDF-SHA256 与手写 RFC 5869 逐字节对齐
        do {
            let masterKey = try CryptoEngine.secureRandomBytes(count: 32)
            let macNonce = try CryptoEngine.secureRandomBytes(count: 16)
            let androidNonce = try CryptoEngine.secureRandomBytes(count: 16)
            let derived = CryptoEngine.sessionKeyBytes(
                try CryptoEngine.deriveSessionKey(
                    masterKey: masterKey,
                    macNonce: macNonce,
                    androidNonce: androidNonce
                )
            )
            var salt = Data()
            salt.append(macNonce)
            salt.append(androidNonce)
            let manual = CryptoEngine.manualHKDF(
                ikm: masterKey,
                salt: salt,
                info: Data(NXLinkProtocol.sessionKeyInfo.utf8),
                outputByteCount: 32
            )
            check("HKDF 输出长度 = 32 字节", derived.count == 32)
            check("HKDF 与手写 RFC 5869 实现逐字节一致", derived == manual)

            let swapped = CryptoEngine.sessionKeyBytes(
                try CryptoEngine.deriveSessionKey(
                    masterKey: masterKey,
                    macNonce: androidNonce,
                    androidNonce: macNonce
                )
            )
            check("salt 拼接顺序（Mac 在前）确实影响派生结果", derived != swapped)
        } catch {
            failed += 1
            print("  [FAIL] HKDF 自检异常：\(error.localizedDescription)")
        }

        // 2. AEAD 布局与篡改检测
        do {
            let key = SymmetricKey(size: .bits256)
            let plaintext = Data("NXLink · 剪贴板明文 256 字节填充 ".utf8)
            let sealed = try CryptoEngine.seal(plaintext, using: key)
            check("密文总长 = 明文 + 28", sealed.count == plaintext.count + 28)

            let base = sealed.startIndex
            let nonce = Data(sealed[base ..< (base + 12)])
            check("前 12 字节为 Nonce 且非全零", nonce.contains { $0 != 0 })

            let reopened = try CryptoEngine.open(sealed, using: key)
            check("round-trip 明文一致", reopened == plaintext)

            var tampered = sealed
            let targetIndex = tampered.startIndex + 12
            tampered[targetIndex] = tampered[targetIndex] ^ 0x01
            checkThrows("密文翻转 1 bit 后解密必须失败") {
                _ = try CryptoEngine.open(tampered, using: key)
            }
            checkThrows("错误会话密钥解密必须失败") {
                _ = try CryptoEngine.open(sealed, using: SymmetricKey(size: .bits256))
            }
        } catch {
            failed += 1
            print("  [FAIL] AEAD 自检异常：\(error.localizedDescription)")
        }

        // 3. HMAC 双向鉴别
        do {
            let key = SymmetricKey(size: .bits256)
            let macId = "mac-uuid-1234"
            let androidId = "nx721j-uuid-5678"
            let macSide = CryptoEngine.authHmacBase64(sessionKey: key, peerDeviceId: androidId)
            let androidSide = CryptoEngine.authHmacBase64(sessionKey: key, peerDeviceId: macId)
            check("HMAC 双向鉴别通过", CryptoEngine.verify(authHmacBase64: macSide, against: macSide))
            check("对端 deviceId 不同的 HMAC 不通过", !CryptoEngine.verify(authHmacBase64: macSide, against: androidSide))
            check("HMAC 前缀 AUTH: 影响输出", CryptoEngine.authHmac(sessionKey: key, peerDeviceId: "X")
                != CryptoEngine.authHmac(sessionKey: key, peerDeviceId: "AUTH:X"))
        }

        // 4. 帧头大端序与粘包 / 半包重组
        do {
            let payloadA = Data(repeating: 0x41, count: 300)
            let payloadB = Data(repeating: 0x42, count: 5)
            let payloadC = Data("NXLink".utf8)
            let frameA = try NXFrame(type: .clipInline, payload: payloadA).encoded()
            let frameB = try NXFrame(type: .pingPong, payload: payloadB).encoded()
            let frameC = try NXFrame(type: .helloAuth, payload: payloadC).encoded()

            check("帧头长度 = 8 字节", frameA.count == 8 + 300)
            check("偏移 4..7 为大端 payloadLen",
                  frameA[4] == 0x00 && frameA[5] == 0x00 && frameA[6] == 0x01 && frameA[7] == 0x2C)
            check("偏移 0..1 为 ASCII NX", frameA[0] == 0x4E && frameA[1] == 0x58)
            check("偏移 2 为版本 0x01", frameA[2] == 0x01)

            let combined = frameA + frameB + frameC
            let decoder = FrameStreamDecoder()
            var decoded: [NXFrame] = []
            var cursor = combined.startIndex
            let strides = [1, 3, 7, 64, 512]
            var strideIndex = 0
            while cursor < combined.endIndex {
                let stride = strides[strideIndex % strides.count]
                let end = min(cursor + stride, combined.endIndex)
                decoded.append(contentsOf: try decoder.append(Data(combined[cursor ..< end])))
                cursor = end
                strideIndex += 1
            }
            check("逐块喂入后解出 3 帧", decoded.count == 3)
            check("帧 1 类型与长度正确", decoded[0].type == .clipInline && decoded[0].payload == payloadA)
            check("帧 2 类型与长度正确", decoded[1].type == .pingPong && decoded[1].payload == payloadB)
            check("帧 3 类型与长度正确", decoded[2].type == .helloAuth && decoded[2].payload == payloadC)
            check("缓冲区无残留半包", decoder.bufferedByteCount == 0)

            checkThrows("非法魔数立即抛错") {
                _ = try FrameStreamDecoder().append(Data([0x00, 0x58, 0x01, 0x02, 0, 0, 0, 0]))
            }
            checkThrows("版本号不支持立即抛错") {
                _ = try FrameStreamDecoder().append(Data([0x4E, 0x58, 0x02, 0x02, 0, 0, 0, 0]))
            }
            checkThrows("payloadLen 超 300000 立即抛错") {
                _ = try FrameStreamDecoder().append(Data([0x4E, 0x58, 0x01, 0x02, 0x00, 0x07, 0xA1, 0x21]))
            }
            let halfFrames = try FrameStreamDecoder().append(Data(frameA.prefix(100)))
            check("半包不产生帧", halfFrames.isEmpty)
        } catch {
            failed += 1
            print("  [FAIL] 帧解析自检异常：\(error.localizedDescription)")
        }

        // 5. JSON Schema 字段名与 null 语义
        do {
            let hello = HelloAuthMessage(
                step: 1,
                role: .android,
                deviceId: "android-uuid",
                deviceName: "NX721J",
                nonceB64: "AAAAAAAAAAAAAAAAAAAAAA==",
                authHmacB64: nil
            )
            let data = try hello.encodedData()
            let object = try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
            let expectedKeys: Set<String> = ["step", "role", "deviceId", "deviceName", "nonceB64", "authHmacB64"]
            check("HELLO_AUTH 字段名完全一致", Set(object.keys) == expectedKeys)
            check("step 1 的 authHmacB64 序列化为 null", object["authHmacB64"] is NSNull)
            check("role 序列化为 \"android\"", (object["role"] as? String) == "android")

            let roundTrip = try JSONDecoder().decode(HelloAuthMessage.self, from: data)
            check("HELLO_AUTH 解码后 null 变回 nil", roundTrip.authHmacB64 == nil && roundTrip.step == 1)

            let step3 = HelloAuthMessage(
                step: 3,
                role: .android,
                deviceId: "android-uuid",
                deviceName: "",
                nonceB64: nil,
                authHmacB64: "aGVsbG8="
            )
            let step3Object = try JSONSerialization.jsonObject(with: try step3.encodedData()) as? [String: Any] ?? [:]
            check("step 3 仍保留 nonceB64 键（值为 null）", step3Object.keys.contains("nonceB64"))

            let clip = try ClipInlineMessage(text: "验证码 8848")
            let clipObject = try JSONSerialization.jsonObject(with: try clip.encodedData()) as? [String: Any] ?? [:]
            let clipKeys: Set<String> = ["clipId", "mimeType", "sha256Hex", "timestampMs", "text"]
            check("CLIP_INLINE 字段名完全一致", Set(clipObject.keys) == clipKeys)
            check("CLIP_INLINE 的 SHA-256 为 64 位小写十六进制",
                  clip.sha256Hex.count == 64 && clip.sha256Hex == clip.sha256Hex.lowercased())
            check("CLIP_INLINE 完整性自校验通过", clip.verifyIntegrity())

            let badClip = ClipInlineMessage(
                clipId: clip.clipId,
                mimeType: clip.mimeType,
                sha256Hex: String(repeating: "0", count: 64),
                timestampMs: clip.timestampMs,
                text: clip.text
            )
            check("篡改文本后完整性校验失败", !badClip.verifyIntegrity())
        } catch {
            failed += 1
            print("  [FAIL] JSON Schema 自检异常：\(error.localizedDescription)")
        }

        // 6. STREAM_CHUNK 明文布局（T4 复用，先在此冻结字节序）
        do {
            let transferId = "550e8400-e29b-41d4-a716-446655440000"
            let body = Data([0xDE, 0xAD, 0xBE, 0xEF])
            let encoded = try NXStreamChunkCodec.encode(
                transferId: transferId,
                fileIndex: 3,
                chunkIndex: 258,
                bytes: body
            )
            check("STREAM_CHUNK 明文长度 = 24 + N", encoded.count == 24 + body.count)
            check("偏移 16..19 为 fileIndex 大端", encoded[16] == 0 && encoded[17] == 0 && encoded[18] == 0 && encoded[19] == 3)
            check("偏移 20..23 为 chunkIndex 大端", encoded[20] == 0 && encoded[21] == 0 && encoded[22] == 0x01 && encoded[23] == 0x02)

            let slice = try NXStreamChunkCodec.decode(payload: encoded)
            check("STREAM_CHUNK 往返 transferId 一致", slice.transferId == transferId)
            check("STREAM_CHUNK 往返 fileIndex / chunkIndex 一致", slice.fileIndex == 3 && slice.chunkIndex == 258)
            check("STREAM_CHUNK 往返数据体一致", slice.bytes == body)

            checkThrows("STREAM_CHUNK 超过 256KB 抛错") {
                _ = try NXStreamChunkCodec.encode(
                    transferId: transferId,
                    fileIndex: 0,
                    chunkIndex: 0,
                    bytes: Data(repeating: 0, count: NXLinkProtocol.streamChunkBodyLimit + 1)
                )
            }
        } catch {
            failed += 1
            print("  [FAIL] STREAM_CHUNK 自检异常：\(error.localizedDescription)")
        }

        // 7. 防回环锁语义（sha 计算幂等 + 与 UTF-8 字节绑定）
        do {
            let text = "NXLink 防回环测试 🚀"
            let a = CryptoEngine.sha256Hex(Data(text.utf8))
            let b = CryptoEngine.sha256Hex(Data(text.utf8))
            let c = CryptoEngine.sha256Hex(Data("\(text) ".utf8))
            check("同一文本的 SHA-256 稳定", a == b)
            check("不同文本的 SHA-256 不同", a != c)
        }

        print("")
        print("结果：\(passed) 项通过，\(failed) 项失败")
        return failed == 0
    }
}
