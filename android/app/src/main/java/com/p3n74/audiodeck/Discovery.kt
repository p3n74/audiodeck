package com.p3n74.audiodeck

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class Discovery(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val multicast = wifi.createMulticastLock("audiodeck").apply {
        setReferenceCounted(false)
    }

    fun acquire() {
        if (!multicast.isHeld) multicast.acquire()
    }

    fun release() {
        if (multicast.isHeld) multicast.release()
    }

    suspend fun scan(): List<FoundHost> = withContext(Dispatchers.IO) {
        val local = localAddress() ?: return@withContext emptyList()
        collect(local, wantedId = null)
    }

    suspend fun find(hostId: String): FoundHost? = withContext(Dispatchers.IO) {
        val local = localAddress() ?: return@withContext null
        collect(local, wantedId = hostId).firstOrNull { it.id == hostId }
    }

    private fun collect(local: LocalV4, wantedId: String?): List<FoundHost> {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            try {
                socket.broadcast = true
            } catch (_: Exception) {
                // A blocked broadcast flag must not abort the scan.
            }
            socket.soTimeout = 200
            try {
                socket.bind(InetSocketAddress(UDP_PORT))
            } catch (_: Exception) {
                socket.bind(InetSocketAddress(0))
            }
            val found = LinkedHashMap<String, FoundHost>()
            val started = System.nanoTime()
            val deadline = started + 2_000_000_000L
            val passiveUntil = started + 500_000_000L
            if (listen(socket, found, wantedId, passiveUntil)) {
                return found.values.toList()
            }
            val heardBeacon = if (wantedId == null) found.isNotEmpty() else found.containsKey(wantedId)
            if (heardBeacon) return found.values.toList()
            sendProbes(socket, local, deadline)
            listen(socket, found, wantedId, deadline)
            return found.values.toList()
        } finally {
            socket.close()
        }
    }

    private fun listen(
        socket: DatagramSocket,
        found: MutableMap<String, FoundHost>,
        wantedId: String?,
        untilNanos: Long,
    ): Boolean {
        val buffer = ByteArray(2048)
        while (true) {
            val remainingNs = untilNanos - System.nanoTime()
            if (remainingNs <= 0L) return false
            socket.soTimeout = (remainingNs / 1_000_000L).toInt().coerceIn(1, 200)
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                return false
            }
            val host = parse(packet) ?: continue
            found[host.id] = host
            if (wantedId != null && host.id == wantedId) return true
        }
    }

    private fun sendProbes(socket: DatagramSocket, local: LocalV4, deadline: Long) {
        val probe = """{"v":1,"type":"probe"}""".toByteArray(Charsets.UTF_8)
        fun send(address: InetAddress) {
            try {
                socket.send(DatagramPacket(probe, probe.size, address, UDP_PORT))
            } catch (_: Exception) {
                // One unreachable address or a blocked broadcast must not abort the scan.
            }
        }
        try {
            send(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
            // Resolving or sending the global broadcast must not abort the scan.
        }
        try {
            send(intToIpv4(local.broadcast))
        } catch (_: Exception) {
            // The subnet broadcast can be unreachable without ending the sweep.
        }
        for (host in hosts(local)) {
            if (System.nanoTime() >= deadline) break
            send(host)
        }
    }

    private fun parse(packet: DatagramPacket): FoundHost? {
        return try {
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optInt("v") != 1 || json.optString("type") != "beacon") return null
            val id = json.optString("id")
            val ip = json.optString("ip")
            val name = json.optString("name")
            val port = json.optInt("port", TCP_PORT)
            if (id.isBlank() || ip.isBlank()) return null
            FoundHost(id, name.ifBlank { ip }, ip, port)
        } catch (_: Exception) {
            null
        }
    }

    private fun localAddress(): LocalV4? {
        val network = connectivity.activeNetwork ?: return null
        val link = connectivity.getLinkProperties(network) ?: return null
        val address = link.linkAddresses.firstOrNull {
            val ip = it.address
            ip is Inet4Address && !ip.isLoopbackAddress
        } ?: return null
        val ip = ipv4ToInt(address.address as Inet4Address)
        val prefix = address.prefixLength.coerceIn(0, 32)
        val scanPrefix = prefix.coerceAtLeast(24)
        val mask = if (scanPrefix == 0) 0 else (-1 shl (32 - scanPrefix))
        return LocalV4(ip, mask)
    }

    private fun hosts(local: LocalV4): List<Inet4Address> {
        val network = local.ip and local.mask
        val count = if (local.mask == 0) 256 else 1 shl (32 - Integer.bitCount(local.mask))
        val capped = count.coerceAtMost(256)
        val list = ArrayList<Inet4Address>(capped)
        for (offset in 1 until (capped - 1)) {
            val host = network + offset
            if (host == local.ip) continue
            list.add(intToIpv4(host))
        }
        return list
    }

    private data class LocalV4(val ip: Int, val mask: Int) {
        val broadcast: Int get() = ip or mask.inv()
    }

    companion object {
        const val UDP_PORT = 47610
        const val TCP_PORT = 47611

        private fun ipv4ToInt(address: Inet4Address): Int {
            val bytes = address.address
            return ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
        }

        private fun intToIpv4(value: Int): Inet4Address {
            val bytes = byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            )
            return InetAddress.getByAddress(bytes) as Inet4Address
        }
    }
}
