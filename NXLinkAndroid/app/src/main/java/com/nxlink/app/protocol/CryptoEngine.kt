package com.nxlink.app.protocol

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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

    private val PROBE_CHALLENGE_PREFIX = byteArrayOf(0x4E, 0x58, 0x50, 0x42)
    private val PROBE_RESPONSE_PREFIX = byteArrayOf(0x4E, 0x58, 0x4F, 0x4B)
    const val PROBE_PACKET_BYTES = 16

    fun makeProbeChallenge(): ByteArray {
        val out = ByteArray(PROBE_PACKET_BYTES)
        System.arraycopy(PROBE_CHALLENGE_PREFIX, 0, out, 0, 4)
        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        System.arraycopy(nonce, 0, out, 4, 12)
        return out
    }

    fun makeProbeResponse(challenge: ByteArray, masterKey: ByteArray): ByteArray? {
        if (challenge.size != PROBE_PACKET_BYTES || masterKey.size != NXLinkProtocol.MASTER_KEY_BYTES) return null
        for (i in 0 until 4) {
            if (challenge[i] != PROBE_CHALLENGE_PREFIX[i]) return null
        }
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(masterKey, HMAC_ALGORITHM))
        val digest = mac.doFinal(challenge)
        val out = ByteArray(PROBE_PACKET_BYTES)
        System.arraycopy(PROBE_RESPONSE_PREFIX, 0, out, 0, 4)
        System.arraycopy(digest, 0, out, 4, 12)
        return out
    }

    fun verifyProbeResponse(challenge: ByteArray, response: ByteArray, masterKey: ByteArray): Boolean {
        if (response.size != PROBE_PACKET_BYTES) return false
        val expected = makeProbeResponse(challenge, masterKey) ?: return false
        return constantTimeEquals(response, expected)
    }

    private val X25519_SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00
    )

    data class EphemeralX25519(val privateKey: PrivateKey, val publicKeyRaw32: ByteArray)

    fun generateEphemeralX25519(): EphemeralX25519 {
        val kpg = KeyPairGenerator.getInstance("XDH")
        kpg.initialize(NamedParameterSpec.X25519, secureRandom)
        val kp: KeyPair = kpg.generateKeyPair()
        val encoded = kp.public.encoded
        val raw32 = encoded.copyOfRange(encoded.size - NXLinkProtocol.X25519_KEY_BYTES, encoded.size)
        return EphemeralX25519(kp.private, raw32)
    }

    fun x25519SharedSecret(privateKey: PrivateKey, peerPublicRaw32: ByteArray): ByteArray {
        require(peerPublicRaw32.size == NXLinkProtocol.X25519_KEY_BYTES) {
            "X25519 公钥必须是 32 字节，实际 ${peerPublicRaw32.size}"
        }
        val spki = ByteArray(X25519_SPKI_PREFIX.size + peerPublicRaw32.size)
        System.arraycopy(X25519_SPKI_PREFIX, 0, spki, 0, X25519_SPKI_PREFIX.size)
        System.arraycopy(peerPublicRaw32, 0, spki, X25519_SPKI_PREFIX.size, peerPublicRaw32.size)
        val peerKey = KeyFactory.getInstance("XDH").generatePublic(X509EncodedKeySpec(spki))
        val ka = KeyAgreement.getInstance("XDH")
        ka.init(privateKey)
        ka.doPhase(peerKey, true)
        return ka.generateSecret()
    }

    fun deriveSessionKeyPfs(
        masterKey: ByteArray,
        ecdhSecret: ByteArray,
        macNonce: ByteArray,
        androidNonce: ByteArray
    ): ByteArray {
        require(masterKey.size == NXLinkProtocol.MASTER_KEY_BYTES) {
            "masterKey 必须是 32 字节，实际 ${masterKey.size}"
        }
        require(ecdhSecret.size == NXLinkProtocol.X25519_KEY_BYTES) {
            "ecdhSecret 必须是 32 字节，实际 ${ecdhSecret.size}"
        }
        require(macNonce.size == NXLinkProtocol.HANDSHAKE_NONCE_BYTES) {
            "macNonce 必须是 16 字节，实际 ${macNonce.size}"
        }
        require(androidNonce.size == NXLinkProtocol.HANDSHAKE_NONCE_BYTES) {
            "androidNonce 必须是 16 字节，实际 ${androidNonce.size}"
        }
        val ikm = ByteArray(masterKey.size + ecdhSecret.size).also {
            System.arraycopy(masterKey, 0, it, 0, masterKey.size)
            System.arraycopy(ecdhSecret, 0, it, masterKey.size, ecdhSecret.size)
        }
        val salt = ByteArray(32).also {
            System.arraycopy(macNonce, 0, it, 0, 16)
            System.arraycopy(androidNonce, 0, it, 16, 16)
        }
        val prk = hkdfExtract(salt, ikm)
        return hkdfExpand(
            prk = prk,
            info = NXLinkProtocol.SESSION_INFO_PFS.toByteArray(Charsets.UTF_8),
            length = NXLinkProtocol.SESSION_KEY_BYTES
        )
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


    data class SecurityFingerprint(val digits: String, val shortTag: String) {
        val formatted: String get() = "$digits · $shortTag"
        val safetyCode: String get() = "安全码 $digits"
    }

    private val PIN6_STRIP_REGEX = Regex("[\\s\\-]+")
    private val PIN6_EXACT_REGEX = Regex("^\\d{6}$")

    fun normalizePin6(raw: String): String? {
        val stripped = raw.replace(PIN6_STRIP_REGEX, "")
        return if (PIN6_EXACT_REGEX.matches(stripped)) stripped else null
    }

    fun deriveMasterKeyFromPin6(pin: String): ByteArray? {
        val clean = normalizePin6(pin) ?: return null
        val prk = hkdfExtract(
            salt = NXLinkProtocol.PIN6_SALT.toByteArray(Charsets.UTF_8),
            ikm = clean.toByteArray(Charsets.UTF_8)
        )
        return hkdfExpand(
            prk = prk,
            info = NXLinkProtocol.PIN6_INFO.toByteArray(Charsets.UTF_8),
            length = NXLinkProtocol.MASTER_KEY_BYTES
        )
    }

    fun deriveMasterKeyBase64FromPin6(pin: String): String? =
        deriveMasterKeyFromPin6(pin)?.let { base64(it) }

    fun pairFingerprint(masterKey: ByteArray): SecurityFingerprint {
        require(masterKey.size == NXLinkProtocol.MASTER_KEY_BYTES) {
            "masterKey 必须是 32 字节，实际 ${masterKey.size}"
        }
        val prefix = NXLinkProtocol.PAIR_FINGERPRINT_PREFIX.toByteArray(Charsets.UTF_8)
        val input = ByteArray(prefix.size + masterKey.size)
        System.arraycopy(prefix, 0, input, 0, prefix.size)
        System.arraycopy(masterKey, 0, input, prefix.size, masterKey.size)
        val digest = sha256(input)
        val digits = formatSixDigitsFromDigest(digest)
        val tag = String.format(
            Locale.US,
            "%02X%02X-%02X%02X",
            digest[4].toInt() and 0xFF,
            digest[5].toInt() and 0xFF,
            digest[6].toInt() and 0xFF,
            digest[7].toInt() and 0xFF
        )
        return SecurityFingerprint(digits, tag)
    }

    fun pairFingerprintFromBase64(base64Text: String): SecurityFingerprint? {
        val bytes = fromBase64(base64Text) ?: return null
        if (bytes.size != NXLinkProtocol.MASTER_KEY_BYTES) return null
        return pairFingerprint(bytes)
    }

    fun sessionFingerprint(sessionKey: ByteArray): String {
        require(sessionKey.size == NXLinkProtocol.SESSION_KEY_BYTES) {
            "sessionKey 必须是 32 字节，实际 ${sessionKey.size}"
        }
        val prefix = NXLinkProtocol.SESSION_FINGERPRINT_PREFIX.toByteArray(Charsets.UTF_8)
        val input = ByteArray(prefix.size + sessionKey.size)
        System.arraycopy(prefix, 0, input, 0, prefix.size)
        System.arraycopy(sessionKey, 0, input, prefix.size, sessionKey.size)
        return formatSixDigitsFromDigest(sha256(input))
    }

    private fun formatSixDigitsFromDigest(digest: ByteArray): String {
        val u32 = ((digest[0].toLong() and 0xFFL) shl 24) or
            ((digest[1].toLong() and 0xFFL) shl 16) or
            ((digest[2].toLong() and 0xFFL) shl 8) or
            (digest[3].toLong() and 0xFFL)
        val mod = (u32 % 1_000_000L).toInt()
        return String.format(Locale.US, "%03d %03d", mod / 1000, mod % 1000)
    }

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun fromBase64(text: String): ByteArray? = runCatching {
        Base64.getDecoder().decode(text.trim())
    }.getOrNull()

    fun isMasterKeyValid(base64Text: String): Boolean {
        val bytes = fromBase64(base64Text) ?: return false
        return bytes.size == NXLinkProtocol.MASTER_KEY_BYTES
    }

    fun extractPairingKey(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (isMasterKeyValid(trimmed)) return trimmed
        deriveMasterKeyBase64FromPin6(trimmed)?.let { return it }
        if (trimmed.startsWith("nxlink://pair", ignoreCase = true)) {
            val query = trimmed.substringAfter('?', "")
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val keyName = part.substring(0, eq)
                val decoded = runCatching {
                    java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                }.getOrNull()?.trim() ?: continue
                if (keyName == "k" && isMasterKeyValid(decoded)) return decoded
                if (keyName == "pin" || keyName == "p") {
                    deriveMasterKeyBase64FromPin6(decoded)?.let { return it }
                }
            }
        }
        return null
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
