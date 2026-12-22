package badfox.logic.mymic

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.Inet4Address
import java.nio.ByteBuffer

/**
 * Tracks Wi-Fi IPv4 subnets and the Android Network used to reach each local receiver address.
 */
object WifiNetworkAddress {
    data class Subnet(
        val network: Network,
        val address: Inet4Address,
        val prefixLength: Int,
    )

    data class CandidateAddress(
        val network: Network,
        val address: Inet4Address,
    )

    private val networkLock = Any()
    private val wifiNetworks = LinkedHashMap<Network, LinkProperties>()
    private val wifiNetworkRequest = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()

    @Volatile
    private var isCallbackRegistered = false

    @Volatile
    private var registeredConnectivityManager: ConnectivityManager? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        /**
         * Adds a Wi-Fi network when Android reports its initial link properties.
         */
        override fun onAvailable(network: Network) {
            val connectivityManager = registeredConnectivityManager ?: return
            connectivityManager.getLinkProperties(network)?.let { linkProperties ->
                synchronized(networkLock) {
                    wifiNetworks[network] = linkProperties
                }
            }
        }

        /**
         * Updates the IPv4 subnet data when a tracked Wi-Fi network changes its link properties.
         */
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            synchronized(networkLock) {
                wifiNetworks[network] = linkProperties
            }
        }

        /**
         * Removes a Wi-Fi network after Android reports that its connection is no longer available.
         */
        override fun onLost(network: Network) {
            synchronized(networkLock) {
                wifiNetworks.remove(network)
            }
        }
    }

    /**
     * Registers for Wi-Fi network changes and returns IPv4 subnets with their owning Android networks.
     */
    fun getSubnets(context: Context): List<Subnet> {
        val connectivityManager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
        registerNetworkCallback(connectivityManager)

        val activeNetwork = connectivityManager.activeNetwork
        val activeCapabilities = activeNetwork?.let(connectivityManager::getNetworkCapabilities)
        if (activeNetwork != null &&
            activeCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        ) {
            connectivityManager.getLinkProperties(activeNetwork)?.let { linkProperties ->
                synchronized(networkLock) {
                    wifiNetworks[activeNetwork] = linkProperties
                }
            }
        }

        val networkLinkProperties = synchronized(networkLock) {
            wifiNetworks.map { (network, linkProperties) -> network to linkProperties }
        }

        return networkLinkProperties
            .flatMap { (network, properties) ->
                properties.linkAddresses.mapNotNull { linkAddress ->
                    val address = linkAddress.address as? Inet4Address ?: return@mapNotNull null
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) return@mapNotNull null

                    val prefixLength = linkAddress.prefixLength
                    if (prefixLength !in MIN_SCAN_PREFIX_LENGTH..MAX_SCAN_PREFIX_LENGTH) {
                        return@mapNotNull null
                    }

                    Subnet(
                        network = network,
                        address = address,
                        prefixLength = prefixLength,
                    )
                }
            }
            .distinctBy { subnet ->
                subnet.network.networkHandle.toString() + ":" +
                    subnet.address.hostAddress!! + "/" + subnet.prefixLength
            }
            .sortedWith(
                compareBy<Subnet> { it.address.hostAddress.orEmpty() }
                    .thenBy { it.network.networkHandle },
            )
    }

    /**
     * Returns remote IPv4 host addresses paired with the Wi-Fi network used to reach each address.
     */
    fun getCandidateAddresses(context: Context): List<CandidateAddress> {
        val candidates = LinkedHashMap<String, CandidateAddress>()
        for (subnet in getSubnets(context)) {
            val localAddress = toUnsignedInt(subnet.address)
            val mask = (IPV4_MASK shl (32 - subnet.prefixLength)) and IPV4_MASK
            val networkAddress = localAddress and mask
            val broadcastAddress = networkAddress or (mask xor IPV4_MASK)

            var candidateAddress = networkAddress + 1
            while (candidateAddress < broadcastAddress) {
                if (candidateAddress != localAddress) {
                    val address = toInet4Address(candidateAddress)
                    val key = subnet.network.networkHandle.toString() + ":" + address.hostAddress!!
                    candidates.putIfAbsent(
                        key,
                        CandidateAddress(
                            network = subnet.network,
                            address = address,
                        ),
                    )
                }
                candidateAddress++
            }
        }

        return candidates.values.toList()
    }

    /**
     * Returns display strings for active Wi-Fi IPv4 subnets scanned for the receiver.
     */
    fun getDisplayNetworks(context: Context): List<String> {
        return getSubnets(context).map { subnet ->
            subnet.address.hostAddress!! + "/" + subnet.prefixLength + "  (Wi-Fi)"
        }
    }

    /**
     * Registers one application-lifetime callback for networks that use the Wi-Fi transport.
     */
    private fun registerNetworkCallback(connectivityManager: ConnectivityManager) {
        if (isCallbackRegistered) return

        synchronized(networkLock) {
            if (isCallbackRegistered) return

            registeredConnectivityManager = connectivityManager
            connectivityManager.registerNetworkCallback(wifiNetworkRequest, networkCallback)
            isCallbackRegistered = true
        }
    }

    private fun toUnsignedInt(address: Inet4Address): Long {
        val bytes = address.address
        return ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)
    }

    private fun toInet4Address(value: Long): Inet4Address {
        val bytes = ByteBuffer.allocate(4).putInt(value.toInt()).array()
        return Inet4Address.getByAddress(bytes) as Inet4Address
    }

    private const val IPV4_MASK = 0xFFFF_FFFFL
    private const val MIN_SCAN_PREFIX_LENGTH = 16
    private const val MAX_SCAN_PREFIX_LENGTH = 30
}
