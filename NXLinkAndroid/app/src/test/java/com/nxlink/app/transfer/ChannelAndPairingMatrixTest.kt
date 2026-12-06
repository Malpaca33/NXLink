package com.nxlink.app.transfer

import com.nxlink.app.protocol.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

class ChannelAndPairingMatrixTest {

    @Test
    fun tailscaleVpnFilterRejectsProxyTunRanges() {
        assertTrue(AirDropManager.isTailscaleIpv4("100.64.0.1"))
        assertTrue(AirDropManager.isTailscaleIpv4("100.127.255.254"))
        assertFalse(AirDropManager.isTailscaleIpv4("198.18.0.1"))
        assertFalse(AirDropManager.isTailscaleIpv4("172.19.0.1"))
        assertFalse(AirDropManager.isTailscaleIpv4("10.163.173.189"))
        assertFalse(AirDropManager.isTailscaleIpv4("192.168.1.10"))
        assertFalse(AirDropManager.isTailscaleIpv4("100.63.255.255"))
        assertFalse(AirDropManager.isTailscaleIpv4("100.128.0.1"))
    }

    @Test
    fun pairingUriParserHandlesDeepLinkAndRawKey() {
        val rawKey = CryptoEngine.base64(CryptoEngine.randomBytes(32))
        val encoded = java.net.URLEncoder.encode(rawKey, "UTF-8")
        assertEquals(rawKey, CryptoEngine.extractPairingKey("nxlink://pair?k=$encoded&n=MacBook%20Pro"))
        assertEquals(rawKey, CryptoEngine.extractPairingKey("  $rawKey  "))
        assertNull(CryptoEngine.extractPairingKey("nxlink://pair?k=invalid_short"))
        assertNull(CryptoEngine.extractPairingKey("https://example.com"))
        assertNull(CryptoEngine.extractPairingKey(""))
    }

    @Test
    fun transferUpgradeMessageRoundTrip() {
        val id = UUID.randomUUID().toString()
        val msg = TransferUpgradeMessage(id, 45678, listOf("127.0.0.1"), ack = false)
        val parsed = TransferUpgradeMessage.parse(msg.toJsonBytes())
        assertEquals(msg, parsed)
        val ack = TransferUpgradeMessage(id, 45678, emptyList(), ack = true)
        assertEquals(ack, TransferUpgradeMessage.parse(ack.toJsonBytes()))
    }

    @Test
    fun concurrentTcpAcceptProbeCompletesWithoutDeadlock() {
        val sessionKey = CryptoEngine.randomBytes(32)
        val transferId = UUID.randomUUID().toString()
        val probe = AirDropManager.expectedTcpProbe(sessionKey, transferId)
        val pool = Executors.newSingleThreadExecutor()
        val server = ServerSocket(0)
        try {
            val serverFuture = pool.submit<Boolean> {
                server.accept().use { s ->
                    s.soTimeout = 500
                    val buf = ByteArray(16)
                    assertEquals(16, s.getInputStream().read(buf))
                    val ok = CryptoEngine.constantTimeEquals(probe, buf)
                    if (ok) {
                        s.getOutputStream().write(probe)
                        s.getOutputStream().flush()
                    }
                    ok
                }
            }
            val startMs = System.currentTimeMillis()
            Socket().use { c ->
                c.connect(InetSocketAddress("127.0.0.1", server.localPort), 500)
                c.soTimeout = 500
                c.getOutputStream().write(probe)
                c.getOutputStream().flush()
                val reply = ByteArray(16)
                assertEquals(16, c.getInputStream().read(reply))
                assertTrue(CryptoEngine.constantTimeEquals(probe, reply))
            }
            assertTrue(serverFuture.get())
            assertTrue(System.currentTimeMillis() - startMs < 400)
        } finally {
            server.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun fakeProxySilentAcceptIsRejectedByProbe() {
        val sessionKey = CryptoEngine.randomBytes(32)
        val transferId = UUID.randomUUID().toString()
        val probe = AirDropManager.expectedTcpProbe(sessionKey, transferId)
        val pool = Executors.newSingleThreadExecutor()
        val fakeProxy = ServerSocket(0)
        try {
            pool.submit {
                runCatching {
                    fakeProxy.accept().use { s ->
                        s.getInputStream().read(ByteArray(16))
                        Thread.sleep(600)
                    }
                }
            }
            var rejected = false
            Socket().use { c ->
                c.connect(InetSocketAddress("127.0.0.1", fakeProxy.localPort), 300)
                c.soTimeout = 200
                c.getOutputStream().write(probe)
                c.getOutputStream().flush()
                try {
                    c.getInputStream().read(ByteArray(16))
                } catch (_: java.net.SocketTimeoutException) {
                    rejected = true
                }
            }
            assertTrue(rejected)
        } finally {
            fakeProxy.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun midTransferHotUpgradeOutOfOrderArrivalPreservesSha256() {
        val payload = CryptoEngine.randomBytes(256 * 1024)
        val expectedSha = CryptoEngine.sha256Hex(payload)
        val transferId = UUID.randomUUID().toString()
        val sessionKey = CryptoEngine.randomBytes(32)

        val bleChunks = ArrayList<StreamChunkSlice>()
        val tcpChunks = ArrayList<StreamChunkSlice>()
        var off = 0
        while (off < payload.size) {
            val isBle = off < 128 * 1024
            val size = if (isBle) 32_768 else 65_536
            val end = minOf(payload.size, off + size)
            val slice = payload.copyOfRange(off, end)
            val frame = CryptoEngine.sealFrame(FrameType.STREAM_CHUNK, StreamChunkCodec.encode(transferId, 0, off, slice), sessionKey)
            val decoded = StreamChunkCodec.decode(CryptoEngine.open(FrameDecoder().append(frame).single().payload, sessionKey))
            if (isBle) bleChunks.add(decoded) else tcpChunks.add(decoded)
            off = end
        }

        val arrivalOrder = tcpChunks + bleChunks.reversed() + listOf(bleChunks[1])
        val tmp = java.io.File.createTempFile("nxlink_ooo_", ".bin")
        try {
            val seen = HashSet<Long>()
            java.io.RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(payload.size.toLong())
                for (c in arrivalOrder) {
                    val key = (c.fileIndex.toLong() shl 32) or (c.chunkIndex.toLong() and 0xFFFFFFFFL)
                    if (seen.add(key)) {
                        raf.seek(c.chunkIndex.toLong() and 0xFFFFFFFFL)
                        raf.write(c.bytes)
                    }
                }
            }
            assertEquals(expectedSha, CryptoEngine.sha256Hex(tmp.readBytes()))
        } finally {
            tmp.delete()
        }
    }
}
