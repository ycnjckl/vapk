package com.vapk.tv.net

import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProfileResolverTest {
    private val defaultId = NetworkProfile.DEFAULT_PROFILE_ID

    @Test
    fun emptySnapshotUsesDefaultProfileId() {
        assertEquals(defaultId, NetworkProfileResolver.profileIdOf(null))
        assertEquals(defaultId, NetworkProfileResolver.profileIdOf(NetworkProfileResolver.Snapshot()))
    }

    @Test
    fun vpnInterfaceAndSubnetsAreNormalizedAndSorted() {
        val a = NetworkProfileResolver.Snapshot(
            transport = "WIFI",
            interfaceName = "wlan0",
            subnets = listOf("c0a80100/24", "c0a80100/24"),
            gateways = listOf("192.168.1.1"),
        )
        val b = NetworkProfileResolver.Snapshot(
            transport = " wifi ",
            interfaceName = " WLAN0 ",
            subnets = listOf("c0a80100/24"),
            gateways = listOf(" 192.168.1.1 "),
        )
        assertEquals(NetworkProfileResolver.profileIdOf(a), NetworkProfileResolver.profileIdOf(b))
        assertTrue(NetworkProfileResolver.profileIdOf(a).matches(Regex("^[0-9a-f]{16}$")))
        assertNotEquals(
            NetworkProfileResolver.profileIdOf(a),
            NetworkProfileResolver.profileIdOf(b.copy(gateways = listOf("10.0.0.1"))),
        )
    }

    @Test
    fun vpnLikeInterfacesAreFiltered() {
        assertTrue(NetworkProfileResolver.isVpnInterfaceName("tun0"))
        assertTrue(NetworkProfileResolver.isVpnInterfaceName("ppp0"))
        assertTrue(NetworkProfileResolver.isVpnInterfaceName("wg0"))
        assertFalse(NetworkProfileResolver.isVpnInterfaceName("wlan0"))
        val snap = NetworkProfileResolver.Snapshot(
            transport = "wifi",
            interfaceName = "tun0",
            subnets = listOf("c0a80100/24"),
            gateways = listOf("192.168.1.1"),
        )
        val noIface = snap.copy(interfaceName = null)
        assertEquals(NetworkProfileResolver.profileIdOf(noIface), NetworkProfileResolver.profileIdOf(snap))

        val onlyVpnIface = NetworkProfileResolver.Snapshot(interfaceName = "ppp0")
        assertEquals(defaultId, NetworkProfileResolver.profileIdOf(onlyVpnIface))
    }

    @Test
    fun subnetExtractionPrefersIpv4AndFallsBackToIpv6() {
        val v4 = java.net.InetAddress.getByName("192.168.1.23")
        val v6 = java.net.InetAddress.getByName("2001:db8::42")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val linkLocal = java.net.InetAddress.getByName("169.254.1.2")
        val linkLocal6 = java.net.InetAddress.getByName("fe80::1")

        val mixed = NetworkProfileResolver.extractSubnets(
            listOf(
                NetworkProfileResolver.AddressInfo(loopback, 8),
                NetworkProfileResolver.AddressInfo(linkLocal, 16),
                NetworkProfileResolver.AddressInfo(linkLocal6, 64),
                NetworkProfileResolver.AddressInfo(v6, 64),
                NetworkProfileResolver.AddressInfo(v4, 24),
            ),
        )
        assertEquals(listOf("c0a80100/24"), mixed)

        val onlyV6 = NetworkProfileResolver.extractSubnets(
            listOf(NetworkProfileResolver.AddressInfo(v6, 64)),
        )
        assertEquals(1, onlyV6.size)
        assertTrue(onlyV6.single().endsWith("/64"))
    }

    @Test
    fun gatewayExtractionSkipsNullAndLoopback() {
        val gateway = java.net.InetAddress.getByName("192.168.1.1")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val gateways = NetworkProfileResolver.extractGateways(listOf(gateway, null, loopback))
        assertEquals(listOf("192.168.1.1"), gateways)
    }

    @Test
    fun dnsIsNotPartOfResolverSnapshotAndDifferentInterfaceDiffers() {
        val a = NetworkProfileResolver.Snapshot("wifi", "wlan0", listOf("c0a80100/24"), listOf("192.168.1.1"))
        val b = NetworkProfileResolver.Snapshot("wifi", "wlan1", listOf("c0a80100/24"), listOf("192.168.1.1"))
        assertNotEquals(NetworkProfileResolver.profileIdOf(a), NetworkProfileResolver.profileIdOf(b))
    }

    @Test
    fun unvalidatedNetworkIsNotResolvedForScheduling() {
        val unvalidated = NetworkProfileResolver.Snapshot(
            transport = "wifi",
            interfaceName = "wlan0",
            subnets = listOf("c0a80100/24"),
            gateways = listOf("192.168.1.1"),
            validated = false,
        )
        val result = NetworkProfileResolver.resolutionOf(unvalidated)
        assertTrue(result is ProfileResolution.NoNetwork)
        assertEquals("unvalidated", (result as ProfileResolution.NoNetwork).reason)
    }

    @Test
    fun resolutionDoesNotFoldEmptyNetworkIntoDefaultProfile() {
        assertTrue(NetworkProfileResolver.resolutionOf(null) is ProfileResolution.NoNetwork)
        assertTrue(NetworkProfileResolver.resolutionOf(NetworkProfileResolver.Snapshot()) is ProfileResolution.NoNetwork)
        val onlyVpn = NetworkProfileResolver.Snapshot(interfaceName = "ppp0")
        assertTrue(NetworkProfileResolver.resolutionOf(onlyVpn) is ProfileResolution.NoNetwork)
        val resolved = NetworkProfileResolver.resolutionOf(
            NetworkProfileResolver.Snapshot("wifi", "wlan0", listOf("c0a80100/24"), listOf("192.168.1.1")),
        )
        assertTrue(resolved is ProfileResolution.Resolved)
        assertNotEquals(defaultId, (resolved as ProfileResolution.Resolved).profileId)
    }

    @Test
    fun differentSubnetOrTransportChangesProfile() {
        val home = NetworkProfileResolver.Snapshot("wifi", "wlan0", listOf("c0a80100/24"), listOf("192.168.1.1"))
        val office = NetworkProfileResolver.Snapshot("wifi", "wlan0", listOf("0a000000/8"), listOf("10.0.0.1"))
        val cellular = NetworkProfileResolver.Snapshot("cellular", "rmnet_data0", listOf("0a000000/8"), listOf("10.0.0.1"))
        assertNotEquals(NetworkProfileResolver.profileIdOf(home), NetworkProfileResolver.profileIdOf(office))
        assertNotEquals(NetworkProfileResolver.profileIdOf(office), NetworkProfileResolver.profileIdOf(cellular))
    }
}
