package com.nxlink.app.transfer

import com.nxlink.app.protocol.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
        val ack = TransferUpgradeMessage(id, 45678, emptyList(), ack = true, ackedOffsets = listOf(1474560L, 0L), upgradeEpoch = 2)
        assertEquals(ack, TransferUpgradeMessage.parse(ack.toJsonBytes()))
        val downgrade = TransferUpgradeMessage(id, -1, emptyList(), ack = false, ackedOffsets = listOf(32768L))
        assertEquals(downgrade, TransferUpgradeMessage.parse(downgrade.toJsonBytes()))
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
            val iv = ByteIntervalSet(payload.size.toLong())
            java.io.RandomAccessFile(tmp, "rw").use { raf ->
                raf.setLength(payload.size.toLong())
                for (c in arrivalOrder) {
                    val off = c.chunkIndex.toLong() and 0xFFFFFFFFL
                    val rec = iv.record(off, c.bytes.size.toLong())
                    assertNotNull(rec)
                    if (rec!!.addedBytes > 0L) {
                        raf.seek(off)
                        raf.write(c.bytes)
                    }
                }
            }
            assertTrue(iv.isComplete)
            assertEquals(payload.size.toLong(), iv.contiguousOffset)
            assertEquals(expectedSha, CryptoEngine.sha256Hex(tmp.readBytes()))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun byteIntervalSetHandlesOverlapZeroByteAndLargeOffsets() {
        val iv = ByteIntervalSet(245_760L)
        val r1 = iv.record(0L, 32_768L)!!
        assertEquals(32_768L, r1.addedBytes)
        val r2 = iv.record(0L, 245_760L)!!
        assertEquals(212_992L, r2.addedBytes)
        assertEquals(245_760L, r2.uniqueBytes)
        assertTrue(iv.isComplete)
        assertNull(iv.record(240_000L, 10_000L))
        assertNull(iv.record(-1L, 10L))

        val empty = ByteIntervalSet(0L)
        assertEquals(0L, empty.record(0L, 0L)?.uniqueBytes)
        assertTrue(empty.isComplete)

        val large = ByteIntervalSet(3_000_000_000L)
        val bigOff = 2_500_000_000L
        val rBig = large.record(bigOff, 245_760L)!!
        assertEquals(245_760L, rBig.addedBytes)
        assertEquals(0L, rBig.contiguousOffset)
    }

    @Test
    fun sanitizeFileNameBlocksTraversal() {
        assertEquals("secret.txt", NXLinkProtocol.sanitizeFileName("../../etc/secret.txt", 0))
        assertEquals("file_3", NXLinkProtocol.sanitizeFileName("...", 3))
        assertEquals("photo.jpg", NXLinkProtocol.sanitizeFileName("photo.jpg", 1))
    }

    @Test
    fun interfaceClassifierIncludesHotspotAndFiltersCellularAndProxy() {
        val snap = TransportNegotiation.classifyInterfaceIps(
            listOf(
                "rmnet_data0" to "10.88.1.2",
                "tun1" to "198.18.0.1",
                "wlan1" to "169.254.1.5",
                "ap0" to "192.168.43.1",
                "wlan0" to "172.20.10.3",
                "tun0" to "100.100.10.2",
                "eth0" to "10.0.0.5"
            )
        )
        assertEquals(listOf("192.168.43.1", "172.20.10.3", "10.0.0.5"), snap.lanIps)
        assertEquals(listOf("100.100.10.2"), snap.vpnIps)
    }

    @Test
    fun candidateRankingPrioritizesUsbThenSameSubnetThenOtherLanThenVpn() {
        val ranked = TransportNegotiation.rankTcpCandidates(
            peerLanIps = listOf("192.168.1.50", "172.20.10.2", "127.0.0.1", "198.18.0.2"),
            peerVpnIps = listOf("100.64.1.9", "198.18.0.3"),
            localLanIps = listOf("172.20.10.3"),
            hasWifiNetwork = true
        )
        assertEquals(
            listOf("127.0.0.1", "172.20.10.2", "192.168.1.50", "100.64.1.9"),
            ranked.map { it.ip }
        )
        assertTrue(ranked[0].isLoopback)
        assertTrue(ranked[1].sameSubnet)
        assertTrue(ranked[1].preferWifiNetwork)
        assertFalse(ranked[2].sameSubnet)
        assertTrue(ranked[3].isVpn)
        assertFalse(ranked[3].preferWifiNetwork)

        val legacyMixed = TransportNegotiation.rankTcpCandidates(
            peerLanIps = listOf("100.88.2.9", "172.20.10.2", "192.168.1.50"),
            peerVpnIps = listOf("100.88.2.9", "100.64.1.9"),
            localLanIps = listOf("172.20.10.3"),
            hasWifiNetwork = true
        )
        assertEquals(
            listOf("172.20.10.2", "192.168.1.50", "100.88.2.9", "100.64.1.9"),
            legacyMixed.map { it.ip }
        )
        assertTrue(legacyMixed[2].isVpn)
        assertFalse(legacyMixed[2].preferWifiNetwork)
        assertTrue(legacyMixed[3].isVpn)
        assertFalse(legacyMixed[3].preferWifiNetwork)
    }

    @Test
    fun apIsolationDetectionMatchesIphoneHotspotFailureOnly() {
        assertTrue(
            TransportNegotiation.detectLikelyApIsolation(
                localLanIps = listOf("172.20.10.3"),
                peerLanIps = listOf("127.0.0.1", "172.20.10.2"),
                tcpSucceeded = false
            )
        )
        assertFalse(
            TransportNegotiation.detectLikelyApIsolation(
                localLanIps = listOf("172.20.10.3"),
                peerLanIps = listOf("172.20.10.2"),
                tcpSucceeded = true
            )
        )
        assertFalse(
            TransportNegotiation.detectLikelyApIsolation(
                localLanIps = listOf("192.168.1.5"),
                peerLanIps = listOf("10.0.0.2"),
                tcpSucceeded = false
            )
        )
    }

    @Test
    fun concurrentRacePicksFastestWorkingCandidateAndCancelsSlowDeadIps() = runBlocking {
        val candidates = TransportNegotiation.rankTcpCandidates(
            peerLanIps = listOf("192.168.99.99", "172.20.10.2"),
            peerVpnIps = listOf("100.64.1.9"),
            localLanIps = listOf("172.20.10.3"),
            hasWifiNetwork = true
        )
        val start = System.currentTimeMillis()
        val won = TransportNegotiation.raceCandidates(
            candidates = candidates,
            overallTimeoutMs = 1_800L,
            loopbackHeadStartMs = 0L,
            probe = { cand ->
                when (cand.ip) {
                    "192.168.99.99" -> { delay(1_500L); null }
                    "172.20.10.2" -> { delay(40L); "OK_HOTSPOT" }
                    else -> { delay(600L); "OK_VPN" }
                }
            },
            cleanup = {}
        )
        val elapsed = System.currentTimeMillis() - start
        assertNotNull(won)
        assertEquals("172.20.10.2", won!!.first.ip)
        assertEquals("OK_HOTSPOT", won.second)
        assertTrue("并发探测不应被慢 IP 串行阻塞，实际耗时 ${elapsed}ms", elapsed < 500L)

        val fallback = TransportNegotiation.raceCandidates<String>(
            candidates = candidates,
            overallTimeoutMs = 300L,
            loopbackHeadStartMs = 0L,
            probe = { null },
            cleanup = {}
        )
        assertNull(fallback)
    }

    @Test
    fun channelTruthNeverFalselyReportsWifiWhenProbeFails() {
        val campusIsolated = TransportNegotiation.evaluateLocalProbe(
            reachedCandidate = null,
            localLanIps = listOf("10.163.173.10"),
            peerLanIps = listOf("10.163.180.20"),
            hasLocalWifi = true,
            probedTcp = true
        )
        assertEquals(ActiveChannel.BLE, campusIsolated.channel)
        assertTrue(campusIsolated.apIsolated)
        assertEquals("isolated", campusIsolated.reportedChannel)
        assertEquals("蓝牙 · Wi-Fi隔离", campusIsolated.badge)
        assertNotNull(campusIsolated.hint)

        val hotspotIsolated = TransportNegotiation.evaluateLocalProbe(
            reachedCandidate = null,
            localLanIps = listOf("172.20.10.3"),
            peerLanIps = listOf("172.20.10.2"),
            hasLocalWifi = true,
            probedTcp = true
        )
        assertEquals(ActiveChannel.BLE, hotspotIsolated.channel)
        assertTrue(hotspotIsolated.apIsolated)
        assertEquals("isolated", hotspotIsolated.reportedChannel)

        val noPortBle = TransportNegotiation.evaluateLocalProbe(
            reachedCandidate = null,
            localLanIps = listOf("192.168.1.5"),
            peerLanIps = listOf("192.168.1.9"),
            hasLocalWifi = true,
            probedTcp = false
        )
        assertEquals(ActiveChannel.BLE, noPortBle.channel)
        assertFalse(noPortBle.apIsolated)
        assertEquals("ble", noPortBle.reportedChannel)
        assertEquals("蓝牙", noPortBle.badge)

        val verifiedWifi = TransportNegotiation.evaluateLocalProbe(
            reachedCandidate = TcpProbeCandidate("192.168.1.9", isLoopback = false, preferWifiNetwork = true, isVpn = false, sameSubnet = true),
            localLanIps = listOf("192.168.1.5"),
            peerLanIps = listOf("192.168.1.9"),
            hasLocalWifi = true,
            probedTcp = true
        )
        assertEquals(ActiveChannel.WIFI, verifiedWifi.channel)
        assertFalse(verifiedWifi.apIsolated)
        assertEquals("wifi", verifiedWifi.reportedChannel)
        assertEquals("Wi-Fi", verifiedWifi.badge)

        val verifiedUsb = TransportNegotiation.evaluateLocalProbe(
            reachedCandidate = TcpProbeCandidate("127.0.0.1", isLoopback = true, preferWifiNetwork = false, isVpn = false, sameSubnet = false),
            localLanIps = listOf("10.163.173.10"),
            peerLanIps = listOf("127.0.0.1", "10.163.173.20"),
            hasLocalWifi = true,
            probedTcp = true
        )
        assertEquals(ActiveChannel.USB, verifiedUsb.channel)
        assertFalse(verifiedUsb.apIsolated)
        assertEquals("usb", verifiedUsb.reportedChannel)
        assertEquals("USB", verifiedUsb.badge)
    }

    @Test
    fun channelTruthReconciliationIsSymmetricAcrossPhoneAndMac() {
        val usb = TransportNegotiation.truthFromWire("usb", false)!!
        val wifi = TransportNegotiation.truthFromWire("wifi", false)!!
        val isolated = TransportNegotiation.truthFromWire("isolated", true)!!
        val ble = TransportNegotiation.truthFromWire("ble", false)!!

        assertEquals(usb, TransportNegotiation.reconcileChannelTruth(ble, usb))
        assertEquals(usb, TransportNegotiation.reconcileChannelTruth(usb, wifi))
        assertEquals(wifi, TransportNegotiation.reconcileChannelTruth(wifi, isolated))
        assertEquals(wifi, TransportNegotiation.reconcileChannelTruth(isolated, wifi))
        assertEquals(isolated, TransportNegotiation.reconcileChannelTruth(ble, isolated))
        assertEquals(isolated, TransportNegotiation.reconcileChannelTruth(isolated, ble))
        assertEquals(ble, TransportNegotiation.reconcileChannelTruth(ble, ble))
        assertEquals("蓝牙 · Wi-Fi隔离", isolated.badge)
        assertEquals("蓝牙", ble.badge)
        assertNull(TransportNegotiation.truthFromWire(null, null))
    }
}
