package com.nxlink.app.transfer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

enum class ActiveChannel(val badge: String) {
    USB("USB"),
    WIFI("Wi-Fi"),
    BLE("BLE"),
    NONE("未连接")
}

data class LocalIpSnapshot(
    val lanIps: List<String>,
    val vpnIps: List<String>
)

data class TcpProbeCandidate(
    val ip: String,
    val isLoopback: Boolean,
    val preferWifiNetwork: Boolean,
    val isVpn: Boolean,
    val sameSubnet: Boolean
)

object TransportNegotiation {

    private val CELLULAR_PREFIXES = listOf("rmnet", "ccmni", "pdp", "wwan", "v4-rmnet", "clat")
    private val PRIMARY_WIFI_PREFIXES = listOf("wlan", "swlan", "ap", "softap")
    private val SECONDARY_LAN_PREFIXES = listOf("eth", "rndis", "usb", "bridge", "tether", "p2p", "ncm")
    private val TUN_PREFIXES = listOf("tun", "utun", "tailscale", "wg", "ppp")

    fun isTailscaleIpv4(ip: String): Boolean {
        val parts = parseIpv4(ip) ?: return false
        return parts[0] == 100 && parts[1] in 64..127
    }

    fun isPrivateLanIpv4(ip: String): Boolean {
        val parts = parseIpv4(ip) ?: return false
        val a = parts[0]
        val b = parts[1]
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    fun isProxyFakeIpv4(ip: String): Boolean {
        val parts = parseIpv4(ip) ?: return true
        val a = parts[0]
        val b = parts[1]
        return (a == 198 && (b == 18 || b == 19)) || (a == 169 && b == 254) || a == 0 || a == 127 || a >= 224
    }

    fun isIphoneHotspotSubnet(ip: String): Boolean = ip.startsWith("172.20.10.")

    fun subnet24(ip: String): String? {
        val parts = parseIpv4(ip) ?: return null
        return "${parts[0]}.${parts[1]}.${parts[2]}"
    }

    fun classifyInterfaceIps(entries: List<Pair<String, String>>): LocalIpSnapshot {
        val lanScored = ArrayList<Pair<Int, String>>()
        val vpn = LinkedHashSet<String>()

        for ((rawName, rawIp) in entries) {
            val iface = rawName.lowercase().trim()
            val ip = rawIp.trim()
            if (parseIpv4(ip) == null) continue
            if (isProxyFakeIpv4(ip)) continue

            if (isTailscaleIpv4(ip)) {
                vpn.add(ip)
                continue
            }

            if (CELLULAR_PREFIXES.any { iface.startsWith(it) }) continue

            val isPrimaryWifi = PRIMARY_WIFI_PREFIXES.any { iface.startsWith(it) }
            val isSecondaryLan = SECONDARY_LAN_PREFIXES.any { iface.startsWith(it) }
            val isTun = TUN_PREFIXES.any { iface.startsWith(it) }

            when {
                isPrimaryWifi -> {
                    val rank = if (isIphoneHotspotSubnet(ip) || ip.startsWith("192.168.")) 0 else 1
                    lanScored.add(rank to ip)
                }
                isSecondaryLan -> lanScored.add(2 to ip)
                !isTun && isPrivateLanIpv4(ip) -> lanScored.add(3 to ip)
            }
        }

        val lan = lanScored.sortedBy { it.first }.map { it.second }.distinct()
        return LocalIpSnapshot(lan, vpn.toList())
    }

    fun rankTcpCandidates(
        peerLanIps: List<String>,
        peerVpnIps: List<String>,
        localLanIps: List<String>,
        hasWifiNetwork: Boolean
    ): List<TcpProbeCandidate> {
        val localSubnets = localLanIps.mapNotNull { subnet24(it) }.toSet()
        val seen = LinkedHashSet<String>()
        val loopback = ArrayList<TcpProbeCandidate>()
        val sameSubnet = ArrayList<TcpProbeCandidate>()
        val otherLan = ArrayList<TcpProbeCandidate>()
        val vpn = ArrayList<TcpProbeCandidate>()

        for (raw in peerLanIps) {
            val ip = raw.trim()
            if (ip.isEmpty() || !seen.add(ip)) continue
            if (ip == "127.0.0.1") {
                loopback.add(TcpProbeCandidate(ip, isLoopback = true, preferWifiNetwork = false, isVpn = false, sameSubnet = false))
                continue
            }
            if (isProxyFakeIpv4(ip)) continue
            if (isTailscaleIpv4(ip)) {
                vpn.add(TcpProbeCandidate(ip, isLoopback = false, preferWifiNetwork = false, isVpn = true, sameSubnet = false))
                continue
            }
            val isSame = subnet24(ip)?.let { it in localSubnets } == true
            val cand = TcpProbeCandidate(ip, isLoopback = false, preferWifiNetwork = hasWifiNetwork, isVpn = false, sameSubnet = isSame)
            if (isSame) sameSubnet.add(cand) else otherLan.add(cand)
        }

        for (raw in peerVpnIps) {
            val ip = raw.trim()
            if (ip.isEmpty() || !isTailscaleIpv4(ip) || !seen.add(ip)) continue
            vpn.add(TcpProbeCandidate(ip, isLoopback = false, preferWifiNetwork = false, isVpn = true, sameSubnet = false))
        }

        return loopback + sameSubnet + otherLan + vpn
    }

    fun detectLikelyApIsolation(
        localLanIps: List<String>,
        peerLanIps: List<String>,
        tcpSucceeded: Boolean
    ): Boolean {
        if (tcpSucceeded) return false
        val localSubnets = localLanIps.mapNotNull { subnet24(it) }.toSet()
        if (localSubnets.isEmpty()) return false
        return peerLanIps.any { peer ->
            val ip = peer.trim()
            ip != "127.0.0.1" && isPrivateLanIpv4(ip) && subnet24(ip) in localSubnets
        }
    }

    suspend fun <T> raceCandidates(
        candidates: List<TcpProbeCandidate>,
        overallTimeoutMs: Long,
        loopbackHeadStartMs: Long = 60L,
        probe: suspend (TcpProbeCandidate) -> T?,
        cleanup: (T) -> Unit
    ): Pair<TcpProbeCandidate, T>? = coroutineScope {
        if (candidates.isEmpty()) return@coroutineScope null
        val hasLoopback = candidates.any { it.isLoopback }
        val winner = CompletableDeferred<Pair<TcpProbeCandidate, T>?>()
        val remaining = AtomicInteger(candidates.size)

        val jobs = candidates.map { candidate ->
            async {
                if (hasLoopback && !candidate.isLoopback && loopbackHeadStartMs > 0L) {
                    delay(loopbackHeadStartMs)
                }
                val result = runCatching { probe(candidate) }.getOrNull()
                if (result != null) {
                    if (!winner.complete(candidate to result)) {
                        runCatching { cleanup(result) }
                    }
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }

        val won = withTimeoutOrNull(overallTimeoutMs) { winner.await() }
        jobs.forEach { it.cancel() }
        won
    }

    private fun parseIpv4(ip: String): IntArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }
}
