package com.vapk.desktop

import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopNetworkProfileTest {
    private val defaultId = NetworkProfile.DEFAULT_PROFILE_ID

    @Test
    fun parsesWindowsDefaultRoutesOnly() {
        val output = """
            IPv4 Route Table
            ===========================================================================
            Active Routes:
            Network Destination        Netmask          Gateway       Interface  Metric
                      0.0.0.0          0.0.0.0      192.168.1.1     192.168.1.23     25
                     10.0.0.0        255.0.0.0         On-link         10.0.0.5    281
                      0.0.0.0          0.0.0.0         On-link        127.0.0.1    331
            ===========================================================================
        """.trimIndent()
        val routes = DesktopNetworkProfile.parseWindowsRoutePrint(output)
        assertEquals(1, routes.size)
        assertEquals("192.168.1.1", routes.first().gateway)
        assertEquals("192.168.1.23", routes.first().interfaceAddress)
    }

    @Test
    fun parsesIpRouteDefault() {
        val output = """
            default via 10.0.0.1 dev wlan0 proto dhcp metric 600
            default via fe80::1 dev eth0 proto ra metric 100 pref medium
            10.0.0.0/8 dev wlan0 scope link
        """.trimIndent()
        val routes = DesktopNetworkProfile.parseIpRouteDefault(output)
        assertEquals(2, routes.size)
        assertEquals("10.0.0.1", routes[0].gateway)
        assertEquals("wlan0", routes[0].interfaceName)
        assertEquals("fe80::1", routes[1].gateway)
        assertEquals("eth0", routes[1].interfaceName)
    }

    @Test
    fun snapshotFingerprintIsStableAndIgnoresVirtualNames() {
        val base = DesktopNetworkProfile.Snapshot(
            interfaceName = "Ethernet",
            mac = "AA:BB:CC:DD:EE:FF",
            subnets = listOf("c0a80100/24"),
            gateways = listOf("192.168.1.1"),
        )
        assertEquals(
            DesktopNetworkProfile.profileIdOf(base),
            DesktopNetworkProfile.profileIdOf(base.copy(interfaceName = "ethernet")),
        )
        assertTrue(DesktopNetworkProfile.profileIdOf(base).matches(Regex("^[0-9a-f]{16}$")))
        assertNotEquals(
            DesktopNetworkProfile.profileIdOf(base),
            DesktopNetworkProfile.profileIdOf(base.copy(subnets = listOf("0a000000/8"))),
        )
        assertEquals(defaultId, DesktopNetworkProfile.profileIdOf(null))
        assertEquals(defaultId, DesktopNetworkProfile.profileIdOf(DesktopNetworkProfile.Snapshot()))
        val tunOnly = DesktopNetworkProfile.Snapshot(interfaceName = "tun0")
        assertEquals(defaultId, DesktopNetworkProfile.profileIdOf(tunOnly))
    }

    @Test
    fun fingerprintPrefersIpv4AndIgnoresMacAndTemporaryIpv6HostBits() {
        val base = DesktopNetworkProfile.Snapshot(
            interfaceName = "WLAN",
            mac = "AA:BB:CC:DD:EE:FF",
            subnets = listOf(
                "c0a80100/24",
                "20010db8000000000000000000000001/128",
                "20010db8000000000000000000000002/128",
            ),
            gateways = listOf("192.168.1.1"),
        )
        val macChanged = base.copy(mac = "11:22:33:44:55:66")
        val ipv6Rotated = base.copy(
            subnets = listOf(
                "c0a80100/24",
                "20010db80000000000000000000000ff/128",
            ),
        )
        val differentIpv6Prefix = base.copy(
            subnets = listOf(
                "c0a80100/24",
                "20010db8000000010000000000000001/128",
            ),
        )
        assertEquals(DesktopNetworkProfile.profileIdOf(base), DesktopNetworkProfile.profileIdOf(macChanged))
        assertEquals(DesktopNetworkProfile.profileIdOf(base), DesktopNetworkProfile.profileIdOf(ipv6Rotated))
        assertEquals(DesktopNetworkProfile.profileIdOf(base), DesktopNetworkProfile.profileIdOf(differentIpv6Prefix))

        assertEquals(
            "20010db8000000000000000000000000/64",
            DesktopNetworkProfile.normalizeSubnetKey("20010db8000000000000000000000001/128"),
        )
        assertEquals("", DesktopNetworkProfile.normalizeSubnetKey(""))
        assertEquals("c0a80100/24", DesktopNetworkProfile.normalizeSubnetKey("c0a80100/24"))
        assertEquals("20010db8000000000000000000000001/129", DesktopNetworkProfile.normalizeSubnetKey("20010db8000000000000000000000001/129"))

        val v6OnlyA = base.copy(
            subnets = listOf("20010db8000000001234567890abcdef/128"),
            gateways = listOf("fe80::1"),
        )
        val v6OnlyB = base.copy(
            subnets = listOf("20010db8000000001234567890abcd00/128"),
            gateways = listOf("fe80::1"),
        )
        val v6Canonical64 = base.copy(
            subnets = listOf("20010db8000000000000000000000000/64"),
            gateways = listOf("fe80::1"),
        )
        val v6Mixed = base.copy(
            subnets = listOf(
                "20010db8000000000000000000000000/64",
                "20010db8000000001234567890abcdef/128",
            ),
            gateways = listOf("fe80::1"),
        )
        assertEquals(DesktopNetworkProfile.profileIdOf(v6OnlyA), DesktopNetworkProfile.profileIdOf(v6OnlyB))
        assertEquals(DesktopNetworkProfile.profileIdOf(v6OnlyA), DesktopNetworkProfile.profileIdOf(v6Canonical64))
        assertEquals(DesktopNetworkProfile.profileIdOf(v6OnlyA), DesktopNetworkProfile.profileIdOf(v6Mixed))
    }

    @Test
    fun ignoredInterfacePrefixesAndVpnDisplayNames() {
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("lo"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("lo0"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("tun0"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("utun3"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("wg0"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("Ethernet 2", "WireGuard Tunnel"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("Local Area Connection", "TAP-Windows Adapter V9"))
        assertTrue(DesktopNetworkProfile.isIgnoredInterface("eth0", "Tailscale"))
        assertFalse(DesktopNetworkProfile.isIgnoredInterface("Ethernet"))
        assertFalse(DesktopNetworkProfile.isIgnoredInterface("WLAN"))
        assertFalse(DesktopNetworkProfile.isIgnoredInterface("Local Area Connection"))
    }

    @Test
    fun ipLiteralValidationIsPureAndRejectsHostnames() {
        assertTrue(DesktopNetworkProfile.isIpLiteral("0.0.0.0"))
        assertTrue(DesktopNetworkProfile.isIpLiteral("192.168.1.1"))
        assertTrue(DesktopNetworkProfile.isIpLiteral("fe80::1"))
        assertTrue(DesktopNetworkProfile.isIpLiteral("2001:db8::1"))
        assertTrue(DesktopNetworkProfile.isIpLiteral("fe80::1%12"))
        assertFalse(DesktopNetworkProfile.isIpLiteral("On-link"))
        assertFalse(DesktopNetworkProfile.isIpLiteral("example.com"))
        assertFalse(DesktopNetworkProfile.isIpLiteral("999.1.1.1"))
        assertFalse(DesktopNetworkProfile.isIpLiteral("1.2.3"))
        assertFalse(DesktopNetworkProfile.isIpLiteral(""))
    }

    @Test
    fun resolutionDoesNotFoldEmptyNetworkIntoDefaultProfile() {
        assertTrue(DesktopNetworkProfile.resolutionOf(null) is ProfileResolution.NoNetwork)
        assertTrue(DesktopNetworkProfile.resolutionOf(DesktopNetworkProfile.Snapshot()) is ProfileResolution.NoNetwork)
        assertTrue(DesktopNetworkProfile.resolutionOf(DesktopNetworkProfile.Snapshot(interfaceName = "tun0")) is ProfileResolution.NoNetwork)
        val resolved = DesktopNetworkProfile.resolutionOf(
            DesktopNetworkProfile.Snapshot(interfaceName = "Ethernet", subnets = listOf("c0a80100/24")),
        )
        assertTrue(resolved is ProfileResolution.Resolved)
        assertNotEquals(defaultId, (resolved as ProfileResolution.Resolved).profileId)
    }

    @Test
    fun overrideNormalizationOnlyAcceptsValidProfileIds() {
        assertEquals("aaaaaaaaaaaaaaaa", DesktopNetworkProfile.normalizeOverride(" AAAAAAAAAAAAAAAA "))
        assertEquals(null, DesktopNetworkProfile.normalizeOverride("default"))
        assertEquals(null, DesktopNetworkProfile.normalizeOverride("short"))
        assertEquals(null, DesktopNetworkProfile.normalizeOverride(null))
    }
}
