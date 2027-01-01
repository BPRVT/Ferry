package android.net

import kotlin.concurrent.thread

class Network

/**
 * Stand-in for Android's ConnectivityManager, which the receiver uses to announce itself again when
 * the network comes back.
 *
 * Java has no notification for that, so this checks every few seconds. Two things count as "the
 * network went away and came back": the PC's addresses changed (Wi-Fi dropped, or a different
 * network), and the PC was asleep — after which iPhones may have forgotten this receiver even though
 * the address is the same.
 */
class ConnectivityManager {

    open class NetworkCallback {
        open fun onAvailable(network: Network) {}
        open fun onLost(network: Network) {}
    }

    private val watchers = HashMap<NetworkCallback, Thread>()

    fun registerDefaultNetworkCallback(callback: NetworkCallback) {
        val watcher = thread(name = "FerryNetworkWatch", isDaemon = true) { watch(callback) }
        synchronized(watchers) { watchers[callback] = watcher }
    }

    fun unregisterNetworkCallback(callback: NetworkCallback) {
        synchronized(watchers) { watchers.remove(callback) }?.interrupt()
    }

    private fun watch(callback: NetworkCallback) {
        val network = Network()
        var known = LanAddresses.current()
        var lastCheckMs = System.currentTimeMillis()
        try {
            while (true) {
                Thread.sleep(POLL_MS)
                val nowMs = System.currentTimeMillis()
                val slept = nowMs - lastCheckMs > ASLEEP_MS
                lastCheckMs = nowMs
                val addresses = LanAddresses.current()
                if (addresses == known && !slept) continue
                if (known.isNotEmpty()) callback.onLost(network)
                if (addresses.isNotEmpty()) callback.onAvailable(network)
                known = addresses
            }
        } catch (_: InterruptedException) { /* unregistered */ }
    }

    private companion object {
        const val POLL_MS = 3_000L
        const val ASLEEP_MS = 15_000L
    }
}
