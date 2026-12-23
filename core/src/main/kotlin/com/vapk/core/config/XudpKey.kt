package com.vapk.core.config

import java.util.Base64

/** Derives the 32-byte base64url XUDP key expected by AndroidLibXrayLite/Xray-core. */
object XudpKey {
    fun fromAndroidId(androidId: String): String {
        val bytes = androidId.toByteArray(Charsets.UTF_8)
        val padded = ByteArray(32)
        System.arraycopy(bytes, 0, padded, 0, minOf(bytes.size, padded.size))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(padded)
    }
}
