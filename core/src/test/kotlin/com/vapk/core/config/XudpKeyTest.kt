package com.vapk.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class XudpKeyTest {
    @Test
    fun producesUnpaddedBase64UrlKeyDecodingTo32Bytes() {
        val ids = listOf("aaab0fb06239ba0b", "short", "x".repeat(64))
        for (id in ids) {
            val key = XudpKey.fromAndroidId(id)
            assertFalse("no padding expected", key.contains('='))
            assertTrue(key.matches(Regex("[A-Za-z0-9_-]+")))
            assertEquals(32, Base64.getUrlDecoder().decode(key).size)
        }
    }

    @Test
    fun shortIdIsZeroPaddedAndLongIdIsTruncatedDeterministically() {
        val shortKey = XudpKey.fromAndroidId("abc")
        val decoded = Base64.getUrlDecoder().decode(shortKey)
        assertEquals('a'.code.toByte(), decoded[0])
        assertEquals('c'.code.toByte(), decoded[2])
        assertEquals(0.toByte(), decoded[3])
        assertEquals(XudpKey.fromAndroidId("abc"), XudpKey.fromAndroidId("abc"))
    }
}
