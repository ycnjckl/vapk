package com.vapk.core.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleJsonTest {
    @Test
    fun parsesFlatAndNestedObjects() {
        val obj = SimpleJson.parseObject(
            """{"status":"success","country":"美国","regionName":"加州","query":"1.2.3.4","success":true,"count":3,"connection":{"isp":"Cloudflare, Inc.","org":"CF"}}""",
        )!!
        assertEquals("success", SimpleJson.optString(obj, "status"))
        assertEquals("美国", SimpleJson.optString(obj, "country"))
        assertTrue(SimpleJson.optBoolean(obj, "success"))
        val connection = obj["connection"] as Map<*, *>
        assertEquals("Cloudflare, Inc.", connection["isp"])
        assertEquals(3L, obj["count"])
    }

    @Test
    fun parsesEscapedUnicode() {
        val obj = SimpleJson.parseObject("""{"country":"\u7f8e\u56fd"}""")!!
        assertEquals("美国", SimpleJson.optString(obj, "country"))
    }
}
