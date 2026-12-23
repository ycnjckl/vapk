package com.vapk.tv.xray

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class XrayApiClientTest {
    @Test
    fun encodesOverrideBalancerTargetProto() {
        val expected = byteArrayOf(
            0x0a, 0x06, 0x61, 0x63, 0x74, 0x69, 0x76, 0x65,
            0x12, 0x06, 0x6e, 0x6f, 0x64, 0x65, 0x2d, 0x31,
        )
        assertArrayEquals(expected, XrayApiClient.encodeOverrideRequest("active", "node-1"))
    }
}
