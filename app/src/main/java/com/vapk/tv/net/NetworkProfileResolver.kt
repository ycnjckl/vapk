package com.vapk.tv.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/**
 * Android adapter that derives a privacy-preserving local network profile id.
 *
 * Uses only ConnectivityManager state (no location/SSID permission). VPN transports and
 * tun/ppp/wg interfaces are ignored so the app's own tunnel never affects the profile.
 * DNS servers are deliberately excluded because Private DNS / DHCP changes would make the
 * fingerprint unstable on the same physical network.
 */
object NetworkProfileResolver {
    private const val VERSION_TAG = "android-v1"

    data class Snapshot(
        val transport: String = "",
        val interfaceName: String? = null,
        val subnets: List<String> = emptyList(),
        val gateways: List<String> = emptyList(),
        val validated: Boolean = true,
    )

    data class AddressInfo(val address: InetAddress?, val prefixLength: Int)

    /** Pure helper: prefer IPv4 subnets; fall back to IPv6 when no IPv4 address exists. */
    fun extractSubnets(addresses: List<AddressInfo>): List<String> {
        val v4 = LinkedHashSet<String>()
        val v6 = LinkedHashSet<String>()
        addresses.forEach { info ->
            val address = info.address
            if (address == null || address.isLoopbackAddress || address.isLinkLocalAddress) return@forEach
            val subnet = NetworkProfile.subnetKey(address.address, info.prefixLength) ?: return@forEach
            if (address is Inet4Address) v4.add(subnet) else if (address is Inet6Address) v6.add(subnet)
        }
        return (if (v4.isNotEmpty()) v4 else v6).toList()
    }

    fun extractGateways(defaultRoutes: List<InetAddress?>): List<String> =
        defaultRoutes.mapNotNull { gw ->
            if (gw == null || gw.isLoopbackAddress) null else gw.hostAddress
        }

    @Volatile
    private var lastConfirmedId: String? = null

    /** Pure mapping from a usable snapshot to a resolution; never falls back to DEFAULT_PROFILE_ID. */
    fun resolutionOf(snapshot: Snapshot?): ProfileResolution {
        if (snapshot == null) return ProfileResolution.NoNetwork()
        if (!snapshot.validated) return ProfileResolution.NoNetwork("unvalidated")
        val normalizedEmpty = snapshot.transport.isBlank() &&
            snapshot.interfaceName.isNullOrBlank() &&
            snapshot.subnets.all { it.isBlank() } &&
            snapshot.gateways.all { it.isBlank() }
        if (normalizedEmpty) return ProfileResolution.NoNetwork()
        val id = profileIdOf(snapshot)
        return if (id == NetworkProfile.DEFAULT_PROFILE_ID) {
            ProfileResolution.NoNetwork("no-usable-interface")
        } else {
            ProfileResolution.Resolved(id)
        }
    }

    fun lastConfirmedProfileId(): String? = lastConfirmedId

    fun resolveProfile(context: Context): ProfileResolution {
        val snapshot = try {
            resolveSnapshot(context)
        } catch (t: Throwable) {
            return ProfileResolution.Failed(t.javaClass.simpleName)
        }
        val resolution = resolutionOf(snapshot)
        if (resolution is ProfileResolution.Resolved) lastConfirmedId = resolution.profileId
        return resolution
    }

    /**
     * Legacy string API: prefer the last confirmed profile during transient failures instead of
     * switching blindly to DEFAULT_PROFILE_ID. Scheduler code must use resolveProfile().
     */
    fun currentProfileId(context: Context): String = when (val r = resolveProfile(context)) {
        is ProfileResolution.Resolved -> r.profileId
        else -> lastConfirmedId ?: NetworkProfile.DEFAULT_PROFILE_ID
    }

    /** Pure fingerprint builder (unit-testable). */
    fun profileIdOf(snapshot: Snapshot?): String {
        if (snapshot == null) return NetworkProfile.DEFAULT_PROFILE_ID
        val transport = snapshot.transport.trim().lowercase(Locale.ROOT)
        val iface = snapshot.interfaceName
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && !isVpnInterfaceName(it) }
        val subnets = snapshot.subnets
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        val gateways = snapshot.gateways
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        if (transport.isEmpty() && iface == null && subnets.isEmpty() && gateways.isEmpty()) {
            return NetworkProfile.DEFAULT_PROFILE_ID
        }
        val parts = ArrayList<String>()
        parts.add(VERSION_TAG)
        if (transport.isNotEmpty()) parts.add(transport)
        if (iface != null) parts.add(iface)
        parts.addAll(subnets)
        parts.addAll(gateways)
        if (parts.size <= 1) return NetworkProfile.DEFAULT_PROFILE_ID
        return NetworkProfile.idOf(*parts.toTypedArray())
    }

    fun isVpnInterfaceName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        return lower.startsWith("tun") || lower.startsWith("ppp") || lower.startsWith("wg")
    }

    private data class Candidate(
        val network: Network,
        val caps: NetworkCapabilities,
        val link: LinkProperties?,
        val transport: String,
        val transportPriority: Int,
        val validated: Boolean,
        val interfaceName: String?,
    )

    private fun resolveSnapshot(context: Context): Snapshot? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val active = cm.activeNetwork
        val activeCaps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        if (active != null && activeCaps != null && isUsable(activeCaps)) {
            val link = runCatching { cm.getLinkProperties(active) }.getOrNull()
            if (!isVpnInterfaceName(link?.interfaceName.orEmpty())) {
                return snapshotOf(activeCaps, link)
            }
        }

        val all = runCatching { cm.allNetworks }.getOrNull().orEmpty()
        val candidates = all.mapNotNull { network ->
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return@mapNotNull null
            if (!isUsable(caps)) return@mapNotNull null
            val link = runCatching { cm.getLinkProperties(network) }.getOrNull()
            if (isVpnInterfaceName(link?.interfaceName.orEmpty())) return@mapNotNull null
            val (transport, priority) = transportOf(caps)
            Candidate(
                network = network,
                caps = caps,
                link = link,
                transport = transport,
                transportPriority = priority,
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                interfaceName = link?.interfaceName,
            )
        }
        val best = candidates.sortedWith(
            compareBy<Candidate> { !it.validated }
                .thenBy { it.transportPriority }
                .thenBy { it.interfaceName.orEmpty().lowercase(Locale.ROOT) },
        ).firstOrNull() ?: return null
        return snapshotOf(best.caps, best.link)
    }

    private fun isUsable(caps: NetworkCapabilities): Boolean =
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    private fun transportOf(caps: NetworkCapabilities): Pair<String, Int> = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi" to 0
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet" to 1
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular" to 2
        else -> "other" to 3
    }

    private fun snapshotOf(caps: NetworkCapabilities, link: LinkProperties?): Snapshot {
        val (transport, _) = transportOf(caps)
        val interfaceName = link?.interfaceName?.takeIf { it.isNotBlank() && !isVpnInterfaceName(it) }
        val subnets = extractSubnets(
            link?.linkAddresses.orEmpty().map { linkAddress ->
                AddressInfo(linkAddress.address, linkAddress.prefixLength)
            },
        )
        val gateways = extractGateways(
            link?.routes.orEmpty()
                .filter { it.isDefaultRoute }
                .map { route -> route.gateway },
        )
        return Snapshot(
            transport = transport,
            interfaceName = interfaceName,
            subnets = subnets,
            gateways = gateways,
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }
}
