package android.net

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** The addresses an iPhone on the same network could reach this PC on. */
object LanAddresses {

    /** Names of adapters that usually lead only to virtual machines on this same PC. */
    private val VIRTUAL_MACHINE_ADAPTERS = Regex("hyper-v|vethernet|vmware|virtualbox|wsl|docker", RegexOption.IGNORE_CASE)

    fun current(): Set<InetAddress> = runCatching {
        choose(
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }
                .flatMap { adapter ->
                    adapter.interfaceAddresses.filter { it.address is Inet4Address }
                        .map { Candidate("${adapter.name} ${adapter.displayName}", it.address, it.networkPrefixLength.toInt()) }
                }
                .toList()
        )
    }.getOrDefault(emptySet())

    internal class Candidate(val adapter: String, val address: InetAddress, val prefix: Int)

    /**
     * One address per network. With both a cable and Wi-Fi on the same network, announcing on each
     * would make Ferry collide with its own name and show up twice in the iPhone's list.
     *
     * Virtual machine adapters are left out, unless there is nothing else: sharing the real network
     * with virtual machines (a Hyper-V "external switch") moves the PC's own address onto one.
     */
    internal fun choose(candidates: List<Candidate>): Set<InetAddress> =
        candidates.filterNot { VIRTUAL_MACHINE_ADAPTERS.containsMatchIn(it.adapter) }
            .ifEmpty { candidates }
            .distinctBy { networkOf(it.address, it.prefix) }
            .map { it.address }
            .toSet()

    private fun networkOf(address: InetAddress, prefix: Int): Int {
        val bits = address.address.fold(0) { all, byte -> (all shl 8) or (byte.toInt() and 0xFF) }
        return if (prefix <= 0) 0 else bits and (-1 shl (32 - prefix.coerceAtMost(32)))
    }
}
