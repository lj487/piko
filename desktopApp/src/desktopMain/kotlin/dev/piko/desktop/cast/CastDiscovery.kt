package dev.piko.desktop.cast

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import dev.piko.shared.log.PikoLog

internal const val CAST_SERVICE_TYPE = "_piko-cast._tcp.local."

internal fun castServiceInfo(name: String, deviceId: String, port: Int): ServiceInfo = ServiceInfo.create(
    CAST_SERVICE_TYPE, name, port, 0, 0,
    mapOf("v" to "1", "id" to deviceId, "platform" to "windows", "path" to "/v1", "pairing" to "code"),
)

internal fun castLanAddresses(): List<InetAddress> = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback && !it.isVirtual && it.supportsMulticast() }
    .flatMap { it.inetAddresses.toList() }
    .filter { it is Inet4Address && isLanAddress(it) && !it.isLoopbackAddress }
    .distinctBy { it.hostAddress }

/** A Bonjour-compatible mDNS registration on each active LAN IPv4 interface. */
internal class CastDiscovery(private val name: String, private val id: String, private val port: Int) : AutoCloseable {
    private val registrations = mutableMapOf<InetAddress, JmDNS>()

    fun refresh(): Boolean {
        val addresses = castLanAddresses()
        registrations.keys.filter { it !in addresses }.forEach { address -> registrations.remove(address)?.close() }
        for (address in addresses.filter { it !in registrations }) {
            var dns: JmDNS? = null
            try {
                dns = JmDNS.create(address, "piko-${id.take(8)}-${address.hostAddress.replace('.', '-')}")
                dns.registerService(castServiceInfo(name, id, port))
                registrations[address] = dns
            } catch (error: Exception) {
                runCatching { dns?.close() }
                PikoLog.w("Cast", "Bonjour registration failed on ${address.hostAddress}", error)
            }
        }
        return registrations.isNotEmpty()
    }

    override fun close() {
        registrations.values.forEach { dns -> runCatching { dns.close() } }
        registrations.clear()
    }
}
