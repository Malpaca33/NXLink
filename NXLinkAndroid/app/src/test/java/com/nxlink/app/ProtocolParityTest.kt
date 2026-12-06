package com.nxlink.app

import com.nxlink.app.protocol.ClipInlineMessage
import com.nxlink.app.protocol.CryptoEngine
import com.nxlink.app.protocol.FrameCodec
import com.nxlink.app.protocol.FrameDecoder
import com.nxlink.app.protocol.FrameType
import com.nxlink.app.protocol.HelloAuthMessage
import com.nxlink.app.protocol.NXLinkProtocol
import com.nxlink.app.protocol.NXProtocolException
import com.nxlink.app.protocol.StreamChunkCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
