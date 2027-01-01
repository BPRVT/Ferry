package com.ferry.windows.android

import android.net.LanAddresses
import com.ferry.receiver.util.Logger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener

/** Something a phone is announcing on the network. */
internal data class Announcement(val kind: Kind, val name: String, val address: InetSocketAddress) {
    enum class Kind(val type: String) {
        /** Wireless debugging is on. The name starts with the phone's id. */
        READY("_adb-tls-connect._tcp.local."),
        /** The phone is showing its pairing page, or has just scanned our QR code. */
        PAIRING("_adb-tls-pairing._tcp.local."),
    }
}

/** Watches the network for phones with Wireless debugging turned on. Calls [onChange] on any thread. */
internal class PhoneFinder(private val onChange: () -> Unit) : AutoCloseable {

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "FerryPhoneFinder").apply { isDaemon = true } }
    private val networks = HashMap<InetAddress, JmDNS>()
    private val found = LinkedHashMap<Pair<Announcement.Kind, String>, Announcement>()

    init {
        // Again and again, because a laptop changes networks.
        worker.scheduleWithFixedDelay({ runCatching { refresh() }.onFailure { Logger.w("Android: search failed: ${it.message}") } }, 0, 4, TimeUnit.SECONDS)
    }

    /** Everything announced now, newest last. */
    val announcements: List<Announcement> get() = synchronized(found) { found.values.toList() }

    private fun refresh() {
        val addresses = LanAddresses.current()
        (networks.keys - addresses).forEach { gone -> networks.remove(gone)?.let { runCatching { it.close() } } }
        (addresses - networks.keys).forEach { address ->
            val jmdns = runCatching { JmDNS.create(address) }
                .onFailure { Logger.w("Android: cannot search on ${address.hostAddress}: ${it.message}") }.getOrNull() ?: return@forEach
            networks[address] = jmdns
            Announcement.Kind.entries.forEach { jmdns.addServiceListener(it.type, Listener(it)) }
        }
    }

    /**
     * Forgets everything and asks the network afresh. A phone gets a new port whenever Wireless
     * debugging is turned on, and if its goodbye was lost, the old port would be remembered for an hour.
     */
    fun searchAgain() {
        if (worker.isShutdown) return
        worker.execute {
            networks.values.forEach { runCatching { it.close() } }
            networks.clear()
            synchronized(found) { found.clear() }
            runCatching { refresh() }
            onChange()
        }
    }

    private inner class Listener(private val kind: Announcement.Kind) : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) = event.dns.requestServiceInfo(event.type, event.name, 1_000)

        override fun serviceResolved(event: ServiceEvent) {
            val address = event.info.inet4Addresses.firstOrNull { it is Inet4Address } ?: return
            val announcement = Announcement(kind, event.name, InetSocketAddress(address, event.info.port))
            val changed = synchronized(found) {
                found.remove(kind to event.name).also { found[kind to event.name] = announcement } != announcement
            }
            if (!changed) return
            Logger.i("Android: found ${kind.name} ${event.name} at ${address.hostAddress}:${event.info.port}")
            onChange()
        }

        override fun serviceRemoved(event: ServiceEvent) {
            synchronized(found) { found.remove(kind to event.name) } ?: return
            Logger.i("Android: gone ${kind.name} ${event.name}")
            onChange()
        }
    }

    override fun close() {
        // Closing JmDNS can take seconds, and nobody needs to wait for it.
        runCatching { worker.execute { networks.values.forEach { runCatching { it.close() } }; networks.clear() } }
        worker.shutdown()
    }
}
