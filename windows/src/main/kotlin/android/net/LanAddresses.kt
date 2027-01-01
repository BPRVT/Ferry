package android.net

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** The addresses an iPhone on the same network could reach this PC on. */
object LanAddresses {

    /** Adapters that only lead to virtual machines on this same PC. */
    private val VIRTUAL_MACHINE_ADAPTERS = Regex("hyper-v|vethernet|vmware|virtualbox|wsl|docker", RegexOption.IGNORE_CASE)

    /**
     * One address per network. With both a cable and Wi-Fi on the same network, announcing on each
     * would make Ferry collide with its own name and show up twice in the iPhone's list.
     */
    fun current(): Set<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }
            .filterNot { VIRTUAL_MACHINE_ADAPTERS.containsMatchIn("${it.name} ${it.displayName}") }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address }
            .distinctBy { networkOf(it.address, it.networkPrefixLength.toInt()) }
            .map { it.address }
            .toSet()
    }.getOrDefault(emptySet())

    private fun networkOf(address: InetAddress, prefix: Int): Int {
        val bits = address.address.fold(0) { all, byte -> (all shl 8) or (byte.toInt() and 0xFF) }
        return if (prefix <= 0) 0 else bits and (-1 shl (32 - prefix.coerceAtMost(32)))
    }
}
