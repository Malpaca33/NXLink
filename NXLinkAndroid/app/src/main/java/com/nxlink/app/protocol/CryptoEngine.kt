package com.nxlink.app.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 与 macOS 端 CryptoEngine.swift 逐字节对齐的密码学引擎。
 *
 * HKDF-SHA256：
 *   ikm  = masterKey(32)
 *   salt = macNonce(16) || androidNonce(16)
 *   info = "NXLink-v1-SessionKey"
 *   L    = 32
 *
 * ChaCha20-Poly1305 组合布局：[nonce(12)][ciphertext(N)][tag(16)]
 * 注意：JCE 的 doFinal 只产出 ciphertext||tag，因此发前手动前置 nonce，收后先切 12 字节。
 */
object CryptoEngine {

    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val AEAD_TRANSFORMATION = "ChaCha20-Poly1305"
    private const val CHACHA_KEY_ALGORITHM = "ChaCha20"

    private val secureRandom = SecureRandom()

    fun randomBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    fun generateMasterKey(): ByteArray = randomBytes(NXLinkProtocol.MASTER_KEY_BYTES)

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String {
        val digest = sha256(bytes)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX_CHARS[value ushr 4])
            out.append(HEX_CHARS[value and 0x0F])
        }
        return out.toString()
    }

    // MARK: - RFC 5869 HKDF-SHA256（手写，标准库无内置）

    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(salt, HMAC_ALGORITHM))
        return mac.doFinal(ikm)
    }

    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length > 0 && length <= 255 * 32) { "非法 HKDF 输出长度 $length" }
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(prk, HMAC_ALGORITHM))

        val out = ByteArray(length)
        var produced = 0
        var block = ByteArray(0)
        var counter = 1

        while (produced < length) {
            mac.reset()
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()

            val copyLength = minOf(block.size, length - produced)
            System.arraycopy(block, 0, out, produced, copyLength)
            produced += copyLength
            counter += 1
        }
        return out
    }

    fun deriveSessionKey(
        masterKey: ByteArray,
        macNonce: ByteArray,
        androidNonce: ByteArray
    ): ByteArray {
        require(masterKey.size == NXLinkProtocol.MASTER_KEY_BYTES) {
            "masterKey 必须是 32 字节，实际 ${masterKey.size}"
        }
        require(macNonce.size == NXLinkProtocol.HANDSHAKE_NONCE_BYTES) {
            "macNonce 必须是 16 字节，实际 ${macNonce.size}"
        }
        require(androidNonce.size == NXLinkProtocol.HANDSHAKE_NONCE_BYTES) {
            "androidNonce 必须是 16 字节，实际 ${androidNonce.size}"
        }

        val salt = ByteArray(32).also {
            System.arraycopy(macNonce, 0, it, 0, 16)
            System.arraycopy(androidNonce, 0, it, 16, 16)
        }
        val prk = hkdfExtract(salt, masterKey)
        return hkdfExpand(
            prk = prk,
            info = NXLinkProtocol.SESSION_INFO.toByteArray(Charsets.UTF_8),
            length = NXLinkProtocol.SESSION_KEY_BYTES
        )
    }

    // MARK: - 双向鉴别 HMAC-SHA256("AUTH:" + peerDeviceId)

    fun authHmac(sessionKey: ByteArray, peerDeviceId: String): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(sessionKey, HMAC_ALGORITHM))
        return mac.doFinal(
            (NXLinkProtocol.AUTH_PREFIX + peerDeviceId).toByteArray(Charsets.UTF_8)
        )
    }

    fun authHmacBase64(sessionKey: ByteArray, peerDeviceId: String): String =
        Base64.getEncoder().encodeToString(authHmac(sessionKey, peerDeviceId))

    fun verifyAuthHmac(expected: String, received: String): Boolean {
        val a = runCatching { Base64.getDecoder().decode(expected) }.getOrNull() ?: return false
        val b = runCatching { Base64.getDecoder().decode(received) }.getOrNull() ?: return false
        return constantTimeEquals(a, b)
    }

    fun constantTimeEquals(lhs: ByteArray, rhs: ByteArray): Boolean {
        if (lhs.size != rhs.size) return false
        var diff = 0
        for (index in lhs.indices) {
            diff = diff or (lhs[index].toInt() xor rhs[index].toInt())
        }
        return diff == 0
    }

    // MARK: - ChaCha20-Poly1305

    fun seal(plaintext: ByteArray, sessionKey: ByteArray): ByteArray {
        val nonce = randomBytes(NXLinkProtocol.AEAD_NONCE_BYTES)
        val cipher = Cipher.getInstance(AEAD_TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sessionKey, CHACHA_KEY_ALGORITHM),
            IvParameterSpec(nonce)
        )
        val ciphertextAndTag = cipher.doFinal(plaintext)

        val out = ByteArray(NXLinkProtocol.AEAD_NONCE_BYTES + ciphertextAndTag.size)
        System.arraycopy(nonce, 0, out, 0, NXLinkProtocol.AEAD_NONCE_BYTES)
        System.arraycopy(ciphertextAndTag, 0, out, NXLinkProtocol.AEAD_NONCE_BYTES, ciphertextAndTag.size)
        return out
    }

    fun open(combined: ByteArray, sessionKey: ByteArray): ByteArray {
        if (combined.size < NXLinkProtocol.AEAD_OVERHEAD) {
            throw NXProtocolException("密文长度 ${combined.size} 不足 28 字节")
        }
        val nonce = combined.copyOfRange(0, NXLinkProtocol.AEAD_NONCE_BYTES)
        val body = combined.copyOfRange(NXLinkProtocol.AEAD_NONCE_BYTES, combined.size)

        val cipher = Cipher.getInstance(AEAD_TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(sessionKey, CHACHA_KEY_ALGORITHM),
            IvParameterSpec(nonce)
        )
        return try {
            cipher.doFinal(body)
        } catch (error: AEADBadTagException) {
            throw NXProtocolException("ChaCha20-Poly1305 认证标签校验失败")
        }
    }

    fun sealFrame(type: FrameType, plaintext: ByteArray, sessionKey: ByteArray): ByteArray {
        val sealed = seal(plaintext, sessionKey)
        if (sealed.size > NXLinkProtocol.MAX_PAYLOAD) {
            throw NXProtocolException("密文 ${sealed.size} 超过帧载荷上限")
        }
        return FrameCodec.encode(type, sealed)
    }

    fun openFrame(frame: NXFrame, sessionKey: ByteArray): ByteArray {
        if (!frame.type.isEncrypted) return frame.payload
        return open(frame.payload, sessionKey)
    }

    // MARK: - Base64 便捷方法

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun fromBase64(text: String): ByteArray? = runCatching {
        Base64.getDecoder().decode(text.trim())
    }.getOrNull()

    fun isMasterKeyValid(base64Text: String): Boolean {
        val bytes = fromBase64(base64Text) ?: return false
        return bytes.size == NXLinkProtocol.MASTER_KEY_BYTES
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
