package com.nxlink.app

import com.nxlink.app.notification.NotificationDedupCache
import com.nxlink.app.notification.NotificationPolicy
import com.nxlink.app.notification.OtpExtractor
import com.nxlink.app.protocol.ClipInlineMessage
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.FrameCodec
import com.nxlink.app.protocol.FrameDecoder
import com.nxlink.app.protocol.FrameType
import com.nxlink.app.protocol.HelloAuthMessage
import com.nxlink.app.protocol.NXLinkProtocol
import com.nxlink.app.protocol.NXProtocolException
import com.nxlink.app.protocol.NotificationSyncMessage
import com.nxlink.app.protocol.PingPongMessage
import com.nxlink.app.protocol.StreamChunkCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ProtocolParityTest {

    private fun hex(text: String): ByteArray =
        text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }


    @Test
    fun hkdfMatchesIndependentVector() {
        val ikm = ByteArray(32) { it.toByte() }
        val salt = ByteArray(16) { 0x11 } + ByteArray(16) { 0x22 }
        val key = CryptoEngine.deriveSessionKey(ikm, salt.copyOfRange(0, 16), salt.copyOfRange(16, 32))
        assertEquals(
            "2c97e499ba0823e6ad72798d6ef8efdf7f562a894c6ee83b0a6d6a1407802a96",
            key.hex()
        )
    }

    @Test
    fun hkdfMatchesRfc5869TestCase1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }

        val prk = hmac(salt, ikm)
        assertEquals(
            "077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5",
            prk.hex()
        )

        var block = ByteArray(0)
        var output = ByteArray(0)
        var counter = 1
        while (output.size < 42) {
            block = hmac(prk, block + info + byteArrayOf(counter.toByte()))
            output += block
            counter++
        }
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            output.copyOf(42).hex()
        )

        val viaEngine = CryptoEngine.deriveSessionKey(
            masterKey = ByteArray(32) { 0x0b },
            macNonce = ByteArray(16) { 0x0b },
            androidNonce = ByteArray(16) { 0x0b }
        )
        assertEquals(32, viaEngine.size)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }


    @Test
    fun chaChaDecryptsIndependentVector() {
        val key = hex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = hex("0102030405060708090a0b0c")
        val ciphertextAndTag = hex(
            "2ad00803673984c72d9a3167a2c4ef7ad18eb37afb295aeec65c44f886ad6d5c" +
                "01b8c6b44959a7ef87"
        )
        val plaintext = CryptoEngine.open(nonce + ciphertextAndTag, key)
        assertEquals("NXLink test vector 你好", String(plaintext, Charsets.UTF_8))
    }

    @Test
    fun chaChaSealUsesNonceThenCiphertextThenTag() {
        val key = ByteArray(32) { it.toByte() }
        val plaintext = "一段足够长的中文，用来确认布局正确".toByteArray()
        val sealed = CryptoEngine.seal(plaintext, key)

        assertEquals(plaintext.size + NXLinkProtocol.AEAD_OVERHEAD, sealed.size)
        assertEquals(plaintext.toList(), CryptoEngine.open(sealed, key).toList())

        val tampered = sealed.copyOf().also { it[20] = (it[20].toInt() xor 0x01).toByte() }
        try {
            CryptoEngine.open(tampered, key)
            fail("篡改后必须抛错")
        } catch (expected: NXProtocolException) {
        }
    }


    @Test
    fun frameHeaderIsBigEndian() {
        val payload = ByteArray(300) { 0x41 }
        val frame = FrameCodec.encode(FrameType.CLIP_INLINE, payload)

        assertEquals(0x4E.toByte(), frame[0])
        assertEquals(0x58.toByte(), frame[1])
        assertEquals(NXLinkProtocol.VERSION, frame[2])
        assertEquals(FrameType.CLIP_INLINE.code, frame[3])
        assertEquals(0x00.toByte(), frame[4])
        assertEquals(0x00.toByte(), frame[5])
        assertEquals(0x01.toByte(), frame[6])
        assertEquals(0x2C.toByte(), frame[7])
        assertEquals(308, frame.size)
    }

    @Test
    fun decoderSurvivesOneByteAtATime() {
        val frames = listOf(
            FrameCodec.encode(FrameType.CLIP_INLINE, "第一帧".toByteArray()),
            FrameCodec.encode(FrameType.PING_PONG, ByteArray(5) { 0x42 }),
            FrameCodec.encode(FrameType.HELLO_AUTH, "NXLink".toByteArray())
        )
        val all = frames.reduce { acc, bytes -> acc + bytes }

        val decoder = FrameDecoder()
        val decoded = ArrayList<Pair<FrameType, ByteArray>>()
        for (byte in all) {
            decoder.append(byteArrayOf(byte)).forEach { decoded += it.type to it.payload }
        }

        assertEquals(3, decoded.size)
        assertEquals("第一帧", String(decoded[0].second))
        assertEquals(FrameType.PING_PONG, decoded[1].first)
        assertEquals("NXLink", String(decoded[2].second))
        assertEquals(0, decoder.bufferedBytes)
    }

    @Test
    fun decoderRejectsBadMagicAndOversize() {
        val badMagic = FrameCodec.encode(FrameType.CLIP_INLINE, ByteArray(0)).also { it[0] = 0x00 }
        try {
            FrameDecoder().append(badMagic)
            fail("非法魔数必须抛错")
        } catch (expected: NXProtocolException) {
        }

        val oversize = FrameCodec.encode(FrameType.CLIP_INLINE, ByteArray(0)).also {
            it[4] = 0x00; it[5] = 0x07; it[6] = 0xA1.toByte(); it[7] = 0x21.toByte()
        }
        try {
            FrameDecoder().append(oversize)
            fail("超限长度必须抛错")
        } catch (expected: NXProtocolException) {
        }
    }


    @Test
    fun helloAuthEmitsNullNotMissingKey() {
        val json = String(
            HelloAuthMessage(1, "android", "device-x", "NX721J", "AAAAAAAAAAAAAAAAAAAAAA==", null)
                .toJsonBytes()
        )
        assertTrue("authHmacB64 必须以 null 出现在 JSON 里", json.contains("\"authHmacB64\":null"))
        assertTrue(json.contains("\"role\":\"android\""))

        val parsed = HelloAuthMessage.parse(json.toByteArray())
        assertEquals(1, parsed.step)
        assertEquals(null, parsed.authHmacB64)
        assertNull(parsed.tcpPort)
    }

    @Test
    fun helloAuthTcpPortAndPingPongChannelFieldsRoundTrip() {
        val hello = HelloAuthMessage(
            step = 2,
            role = "mac",
            deviceId = "mac-1",
            deviceName = "MacBook Pro",
            nonceB64 = "AAAAAAAAAAAAAAAAAAAAAA==",
            authHmacB64 = "BBBBBBBBBBBBBBBBBBBBBB==",
            lanIps = listOf("10.163.173.12"),
            vpnIps = listOf("100.64.0.2"),
            tcpPort = 54321
        )
        val helloJson = String(hello.toJsonBytes(), Charsets.UTF_8)
        assertTrue(helloJson.contains("\"tcpPort\":54321"))
        val parsedHello = HelloAuthMessage.parse(hello.toJsonBytes())
        assertEquals(54321, parsedHello.tcpPort)
        assertEquals(listOf("10.163.173.12"), parsedHello.lanIps)

        val ping = PingPongMessage(
            ping = true,
            ts = 1733660000000L,
            reportedChannel = "isolated",
            apIsolated = true
        )
        val pingJson = String(ping.toJsonBytes(), Charsets.UTF_8)
        assertTrue(pingJson.contains("\"reportedChannel\":\"isolated\""))
        assertTrue(pingJson.contains("\"apIsolated\":true"))
        val parsedPing = PingPongMessage.parse(ping.toJsonBytes())
        assertEquals(ping, parsedPing)

        val legacyPong = PingPongMessage.parse("{\"ping\":false,\"ts\":42}".toByteArray(Charsets.UTF_8))
        assertFalse(legacyPong.ping)
        assertEquals(42L, legacyPong.ts)
        assertNull(legacyPong.reportedChannel)
        assertNull(legacyPong.apIsolated)
    }

    @Test
    fun clipIntegrityDetectsTampering() {
        val message = ClipInlineMessage.create("验证码 8848")
        assertTrue(message.verifyIntegrity())

        val tampered = message.copy(text = "验证码 9999")
        assertTrue(!tampered.verifyIntegrity())
        assertEquals(64, message.sha256Hex.length)
        assertNotEquals(message.clipId, ClipInlineMessage.create("验证码 8848").clipId)
    }


    @Test
    fun streamChunkLayoutMatchesContract() {
        val transferId = "550e8400-e29b-41d4-a716-446655440000"
        val body = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        val payload = StreamChunkCodec.encode(transferId, 3, 258, body)

        assertEquals(28, payload.size)
        assertEquals(0x00.toByte(), payload[16])
        assertEquals(0x03.toByte(), payload[19])
        assertEquals(0x01.toByte(), payload[22])
        assertEquals(0x02.toByte(), payload[23])

        val slice = StreamChunkCodec.decode(payload)
        assertEquals(transferId, slice.transferId)
        assertEquals(3, slice.fileIndex)
        assertEquals(258, slice.chunkIndex)
        assertEquals(body.toList(), slice.bytes.toList())
    }

    @Test
    fun oversizeChunkIsRejected() {
        try {
            StreamChunkCodec.encode(
                "550e8400-e29b-41d4-a716-446655440000",
                0, 0,
                ByteArray(NXLinkProtocol.CHUNK_BODY_LIMIT + 1)
            )
            fail("超过 256KB 必须抛错")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun x25519PfsSessionKeyMatchesBothSides() {
        val master = CryptoEngine.generateMasterKey()
        val macNonce = CryptoEngine.randomBytes(16)
        val androidNonce = CryptoEngine.randomBytes(16)
        val alice = CryptoEngine.generateEphemeralX25519()
        val bob = CryptoEngine.generateEphemeralX25519()

        assertEquals(32, alice.publicKeyRaw32.size)
        assertEquals(32, bob.publicKeyRaw32.size)

        val secretA = CryptoEngine.x25519SharedSecret(alice.privateKey, bob.publicKeyRaw32)
        val secretB = CryptoEngine.x25519SharedSecret(bob.privateKey, alice.publicKeyRaw32)
        assertTrue(CryptoEngine.constantTimeEquals(secretA, secretB))

        val keyA = CryptoEngine.deriveSessionKeyPfs(master, secretA, macNonce, androidNonce)
        val keyB = CryptoEngine.deriveSessionKeyPfs(master, secretB, macNonce, androidNonce)
        assertTrue(CryptoEngine.constantTimeEquals(keyA, keyB))

        val v1Key = CryptoEngine.deriveSessionKey(master, macNonce, androidNonce)
        assertTrue(!CryptoEngine.constantTimeEquals(keyA, v1Key))
    }

    @Test
    fun pin6DerivationAndFingerprintsMatchIndependentVector() {
        val expectedHex = "acdf26ef220194a1bfe6d48d9361bd8f2314d02d2f0e284e93020e5baed38654"
        val expectedB64 = "rN8m7yIBlKG/5tSNk2G9jyMU0C0vDihOkwIOW67ThlQ="

        val mk = CryptoEngine.deriveMasterKeyFromPin6("123456")!!
        assertEquals(expectedHex, mk.hex())
        assertEquals(expectedB64, CryptoEngine.base64(mk))
        assertEquals(expectedB64, CryptoEngine.deriveMasterKeyBase64FromPin6("123 456"))
        assertEquals(expectedB64, CryptoEngine.deriveMasterKeyBase64FromPin6("123-456"))
        assertEquals(expectedB64, CryptoEngine.extractPairingKey(" 123 - 456 "))
        assertEquals(expectedB64, CryptoEngine.extractPairingKey("nxlink://pair?pin=123456"))
        assertEquals(expectedB64, CryptoEngine.extractPairingKey("nxlink://pair?p=123-456"))

        assertNull(CryptoEngine.deriveMasterKeyFromPin6("12345"))
        assertNull(CryptoEngine.deriveMasterKeyFromPin6("1234567"))
        assertNull(CryptoEngine.deriveMasterKeyFromPin6("12345a"))
        assertNull(CryptoEngine.deriveMasterKeyFromPin6(""))

        val pairFp = CryptoEngine.pairFingerprint(mk)
        assertEquals("082 897", pairFp.digits)
        assertEquals("D645-F0D3", pairFp.shortTag)
        assertEquals("082 897 · D645-F0D3", pairFp.formatted)
        assertEquals("安全码 082 897", pairFp.safetyCode)
        assertEquals(pairFp, CryptoEngine.pairFingerprintFromBase64(expectedB64))

        assertEquals("184 468", CryptoEngine.sessionFingerprint(mk))
    }

    @Test
    fun notificationSyncFrameRoundTripAndEncryption() {
        assertEquals(0x0A.toByte(), FrameType.NOTIFICATION_SYNC.code)
        assertTrue(FrameType.NOTIFICATION_SYNC.isEncrypted)

        val sessionKey = CryptoEngine.deriveMasterKeyFromPin6("123456")!!
        val otpMsg = NotificationSyncMessage(
            id = "notif-1",
            packageName = "com.android.mms",
            appName = "短信",
            title = "验证码",
            body = "【支付宝】您的验证码是 849201，5分钟内有效",
            otpCode = "849201",
            timestampMs = 1733660000000L,
            isOtp = true
        )
        val rawJson = String(otpMsg.toJsonBytes(), Charsets.UTF_8)
        assertTrue(rawJson.contains("\"otpCode\":\"849201\""))
        assertTrue(rawJson.contains("\"isOtp\":true"))
        assertTrue(rawJson.contains("\"timestampMs\":1733660000000"))

        val sealed = CryptoEngine.sealFrame(FrameType.NOTIFICATION_SYNC, otpMsg.toJsonBytes(), sessionKey)
        val decodedFrame = FrameDecoder().append(sealed).single()
        assertEquals(FrameType.NOTIFICATION_SYNC, decodedFrame.type)
        val plain = CryptoEngine.openFrame(decodedFrame, sessionKey)
        assertEquals(otpMsg, NotificationSyncMessage.parse(plain))

        val plainMsg = otpMsg.copy(id = "notif-2", otpCode = null, isOtp = false)
        val nullJson = String(plainMsg.toJsonBytes(), Charsets.UTF_8)
        assertTrue(nullJson.contains("\"otpCode\":null"))
        assertEquals(plainMsg, NotificationSyncMessage.parse(plainMsg.toJsonBytes()))
    }

    @Test
    fun otpExtractorHandlesChineseEnglishAndRejectsNoise() {
        assertEquals("849201", OtpExtractor.extract("短信", "【支付宝】您的验证码是 849201，5分钟内有效"))
        assertEquals("639182", OtpExtractor.extract("微信", "【微信】校验码：639182（请勿泄露）"))
        assertEquals("492018", OtpExtractor.extract("银行", "您的动态码为492018，用于登录"))
        assertEquals("849201", OtpExtractor.extract("短信", "849201 是您的登录验证码"))
        assertEquals("5521", OtpExtractor.extract("验证码", "5521"))
        assertEquals("482910", OtpExtractor.extract("GitHub", "Your verification code is 482910"))
        assertEquals("739204", OtpExtractor.extract("Auth", "Use OTP: 739204 to sign in. Do not share."))
        assertEquals("582910", OtpExtractor.extract("Google", "G-582910 is your Google verification code."))
        assertEquals("9012", OtpExtractor.extract("Bank", "Your PIN is 9012"))
        assertEquals("A7B9C2", OtpExtractor.extract("Security", "安全码：A7B9C2，请勿告知他人"))
        assertEquals("7K2M9P", OtpExtractor.extract("Login", "Security code: 7K2M9P"))

        assertNull(OtpExtractor.extract("客服", "客服电话 400-800-1234，欢迎致电"))
        assertNull(OtpExtractor.extract("通知", "您的订单 2026-12-08 已发货，手机号 13812345678"))
        assertNull(OtpExtractor.extract("短信", "验证码：请拨打 13800138000 咨询"))
        assertNull(OtpExtractor.extract("短信", "验证码有效期至2026年12月08日 14:30"))
        assertNull(OtpExtractor.extract("Auth", "Your verification code has expired, please request again"))
        assertNull(OtpExtractor.extract("银行", "消费 1280 元，余额 54321 元"))
    }

    @Test
    fun notificationDedupAndPolicyRestraint() {
        var now = 1_000L
        val dedup = NotificationDedupCache(windowMs = 10_000L, clock = { now })
        assertFalse(dedup.isDuplicate("com.android.mms|验证码|849201"))
        now = 5_000L
        assertTrue(dedup.isDuplicate("com.android.mms|验证码|849201"))
        now = 12_000L
        assertFalse(dedup.isDuplicate("com.android.mms|验证码|849201"))

        assertFalse(NotificationPolicy.shouldForward("com.nxlink.app", "com.nxlink.app", false, false, "123456", emptySet()))
        assertFalse(NotificationPolicy.shouldForward("com.android.mms", "com.nxlink.app", true, false, "123456", emptySet()))
        assertFalse(NotificationPolicy.shouldForward("com.android.mms", "com.nxlink.app", false, true, "123456", emptySet()))
        assertTrue(NotificationPolicy.shouldForward("com.android.mms", "com.nxlink.app", false, false, "123456", emptySet()))
        assertFalse(NotificationPolicy.shouldForward("com.chat.app", "com.nxlink.app", false, false, null, emptySet()))
        assertTrue(NotificationPolicy.shouldForward("com.chat.app", "com.nxlink.app", false, false, null, setOf("com.chat.app")))
    }

    @Test
    fun encryptedTcpProbeParity() {
        val pinKey = CryptoEngine.deriveMasterKeyFromPin6("123456")!!
        val fixedChallenge = byteArrayOf(0x4E, 0x58, 0x50, 0x42, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val resp = CryptoEngine.makeProbeResponse(fixedChallenge, pinKey)
        assertTrue(resp != null)
        assertEquals(16, resp!!.size)
        assertTrue(CryptoEngine.verifyProbeResponse(fixedChallenge, resp, pinKey))
        assertFalse(CryptoEngine.verifyProbeResponse(fixedChallenge, ByteArray(16), pinKey))
        val wrongKey = ByteArray(32) { 0x55 }
        assertFalse(CryptoEngine.verifyProbeResponse(fixedChallenge, resp, wrongKey))
        assertEquals("4e584f4bf8c5683d2653d822f375e9a5", resp.joinToString("") { "%02x".format(it) })
    }
}
