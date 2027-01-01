package android.net.nsd

import android.net.LanAddresses
import com.ferry.receiver.util.Logger
import java.net.InetAddress
import java.util.concurrent.Executors
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

class NsdServiceInfo {
    var serviceName: String = ""
    var serviceType: String = ""
    var port: Int = 0
    var host: InetAddress? = null
    internal val attributes = LinkedHashMap<String, String>()

    fun setAttribute(key: String, value: String) { attributes[key] = value }
}

/**
 * Stand-in for Android's NsdManager — how the iPhone finds this PC.
 *
 * Built on JmDNS, which speaks mDNS itself, so the PC does not need Apple's Bonjour installed.
 * JmDNS works on one network address at a time, so there is one instance per network.
 *
 * All work runs on a single background thread: registering blocks for a second or two while the
 * name is checked for conflicts, and unregister-then-register has to happen in that order.
 */
class NsdManager {

    interface RegistrationListener {
        fun onServiceRegistered(serviceInfo: NsdServiceInfo)
        fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int)
        fun onServiceUnregistered(serviceInfo: NsdServiceInfo)
        fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int)
    }

    interface DiscoveryListener {
        fun onServiceFound(info: NsdServiceInfo)
        fun onDiscoveryStarted(serviceType: String)
        fun onDiscoveryStopped(serviceType: String)
        fun onServiceLost(info: NsdServiceInfo)
        fun onStartDiscoveryFailed(serviceType: String, errorCode: Int)
        fun onStopDiscoveryFailed(serviceType: String, errorCode: Int)
    }

    interface ResolveListener {
        fun onServiceResolved(info: NsdServiceInfo)
        fun onResolveFailed(info: NsdServiceInfo, errorCode: Int)
    }

    private class Registration(val info: NsdServiceInfo, val published: List<Pair<JmDNS, ServiceInfo>>)

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "FerryMdns").apply { isDaemon = true } }

    // Worker thread only.
    private val instances = HashMap<InetAddress, JmDNS>()
    private val registrations = HashMap<RegistrationListener, Registration>()

    @Suppress("UNUSED_PARAMETER")
    fun registerService(info: NsdServiceInfo, protocol: Int, listener: RegistrationListener) {
        worker.execute {
            val published = refreshInstances().mapNotNull { jmdns ->
                runCatching {
                    val service = ServiceInfo.create(
                        "${info.serviceType}.local.", info.serviceName, info.port, 0, 0, info.attributes
                    )
                    jmdns.registerService(service)
                    jmdns to service
                }.onFailure { Logger.e("mDNS: could not announce ${info.serviceType}", it) }.getOrNull()
            }
            if (published.isEmpty()) {
                Logger.w("mDNS: no network to announce ${info.serviceType} on")
                listener.onRegistrationFailed(info, FAILURE_INTERNAL_ERROR)
                return@execute
            }
            registrations[listener] = Registration(info, published)
            info.serviceName = published.first().second.name   // JmDNS renames on a clash, like Android
            listener.onServiceRegistered(info)
        }
    }

    fun unregisterService(listener: RegistrationListener) {
        worker.execute {
            val registration = registrations.remove(listener) ?: return@execute
            registration.published.forEach { (jmdns, service) -> runCatching { jmdns.unregisterService(service) } }
            listener.onServiceUnregistered(registration.info)
        }
    }

    /** Opens JmDNS on networks that have appeared and closes it on ones that have gone. */
    private fun refreshInstances(): Collection<JmDNS> {
        val addresses = LanAddresses.current()
        (instances.keys - addresses).forEach { gone -> instances.remove(gone)?.let { runCatching { it.close() } } }
        (addresses - instances.keys).forEach { address ->
            runCatching { JmDNS.create(address) }
                .onSuccess { instances[address] = it; Logger.i("mDNS: announcing on ${address.hostAddress}") }
                .onFailure { Logger.e("mDNS: could not open ${address.hostAddress}", it) }
        }
        return instances.values.toList()
    }

    // Looking up other devices drives only the TV remote's play/pause button, which a PC has no
    // equivalent of, so the Windows app does not search.
    @Suppress("UNUSED_PARAMETER")
    fun discoverServices(serviceType: String, protocol: Int, listener: DiscoveryListener) {}
    @Suppress("UNUSED_PARAMETER")
    fun stopServiceDiscovery(listener: DiscoveryListener) {}
    @Suppress("UNUSED_PARAMETER")
    fun resolveService(info: NsdServiceInfo, listener: ResolveListener) {}

    /** Says goodbye on the network, so the PC leaves the iPhone's list at once when Ferry closes. */
    fun shutdown() {
        worker.execute { instances.values.forEach { runCatching { it.close() } }; instances.clear() }
        worker.shutdown()
        runCatching { worker.awaitTermination(SHUTDOWN_WAIT_S, java.util.concurrent.TimeUnit.SECONDS) }
    }

    companion object {
        const val PROTOCOL_DNS_SD = 1
        const val FAILURE_INTERNAL_ERROR = 0
        const val FAILURE_ALREADY_ACTIVE = 3
        private const val SHUTDOWN_WAIT_S = 4L
    }
}
