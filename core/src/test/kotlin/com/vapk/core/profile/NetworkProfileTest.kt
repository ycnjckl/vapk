package com.vapk.core.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProfileTest {
    @Test
    fun idsAreStableAndNormalizeCaseWhitespaceAndEmptyParts() {
        val a = NetworkProfile.idOf("android-v1", "WIFI", "wlan0", "c0a80100/24", "192.168.1.1")
        val b = NetworkProfile.idOf(" android-v1 ", "wifi", "WLAN0", "c0a80100/24", " 192.168.1.1 ")
        assertEquals(a, b)
        assertTrue(NetworkProfile.isValidId(a))
        assertEquals(16, a.length)
    }

    @Test
    fun differentNetworkCharacteristicsProduceDifferentIds() {
        val home = NetworkProfile.idOf("android-v1", "wifi", "wlan0", "c0a80100/24", "192.168.1.1")
        val office = NetworkProfile.idOf("android-v1", "wifi", "wlan0", "0a000000/8", "10.0.0.1")
        val cell = NetworkProfile.idOf("android-v1", "cell", "rmnet_data0", "0a000000/8", "10.0.0.1")
        assertNotEquals(home, office)
        assertNotEquals(home, cell)
        assertNotEquals(office, cell)
    }

    @Test
    fun encodingAvoidsPartBoundaryCollisionsAndIgnoresEmptyParts() {
        assertNotEquals(NetworkProfile.idOf("a", "bc"), NetworkProfile.idOf("ab", "c"))
        assertEquals(NetworkProfile.idOf("a", "b"), NetworkProfile.idOf("a", "", "b"))
    }

    @Test
    fun emptyInputsUseFixedDefaultHexId() {
        assertEquals("47dc982b36d46084", NetworkProfile.DEFAULT_PROFILE_ID)
        assertEquals(NetworkProfile.DEFAULT_PROFILE_ID, NetworkProfile.idOf())
        assertEquals(NetworkProfile.DEFAULT_PROFILE_ID, NetworkProfile.idOf(null, "", "   "))
        assertTrue(NetworkProfile.isValidId(NetworkProfile.DEFAULT_PROFILE_ID))
        assertNotEquals(NetworkProfile.DEFAULT_PROFILE_ID, "default")
        assertFalse(NetworkProfile.isValidId("default"))
        assertFalse(NetworkProfile.isValidId("47DC982B36D46084"))
        assertFalse(NetworkProfile.isValidId("47dc982b36d4608"))
        assertFalse(NetworkProfile.isValidId("47dc982b36d460849"))
        assertFalse(NetworkProfile.isValidId("47dc982b36d4608g"))
    }

    @Test
    fun subnetKeyMasksIpv4AndIpv6Prefixes() {
        val ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 23)
        assertEquals("c0a80100/24", NetworkProfile.subnetKey(ip, 24))
        assertEquals("c0a80000/16", NetworkProfile.subnetKey(ip, 16))
        assertEquals("c0a80000/20", NetworkProfile.subnetKey(ip, 20))
        assertEquals("80000000/1", NetworkProfile.subnetKey(ip, 1))
        assertEquals("00000000/0", NetworkProfile.subnetKey(ip, 0))
        assertEquals("c0a80117/32", NetworkProfile.subnetKey(ip, 32))

        val v6 = ByteArray(16) { (it + 1).toByte() }
        assertEquals("01020304050607080000000000000000/64", NetworkProfile.subnetKey(v6, 64))
        assertEquals(
            "0102030405060708090a0b0c0d0e0f10/128",
            NetworkProfile.subnetKey(v6, 128),
        )
        assertEquals(null, NetworkProfile.subnetKey(ip, 33))
        assertEquals(null, NetworkProfile.subnetKey(ip, -1))
        assertEquals(null, NetworkProfile.subnetKey(ByteArray(0), 0))
    }
}
