package android.net

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class LanAddressesTest {

    private fun on(adapter: String, address: String) = LanAddresses.Candidate(adapter, InetAddress.getByName(address), 24)
    private fun chosen(vararg candidates: LanAddresses.Candidate) = LanAddresses.choose(candidates.toList()).map { it.hostAddress }

    @Test fun `ignores adapters for virtual machines beside a real one`() = assertEquals(
        listOf("192.168.1.20"),
        chosen(on("eth3 Hyper-V Virtual Ethernet Adapter", "172.20.0.1"), on("wlan0 Intel(R) Wi-Fi 6 AX201", "192.168.1.20")),
    )

    @Test fun `uses a virtual adapter when it is the only way to the network`() = assertEquals(
        listOf("192.168.1.20"), chosen(on("eth3 Hyper-V Virtual Ethernet Adapter", "192.168.1.20")),
    )

    @Test fun `cable and Wi-Fi on one network count once`() = assertEquals(
        listOf("192.168.1.20"), chosen(on("eth0 Realtek", "192.168.1.20"), on("wlan0 Intel", "192.168.1.21")),
    )
}
