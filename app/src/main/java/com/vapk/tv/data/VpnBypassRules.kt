package com.vapk.tv.data

/**
 * Normalizes the app-level VPN package lists used by both [VpnAppMode] modes:
 *  - bypass list: packages excluded from the VPN (`addDisallowedApplication`);
 *  - proxy list: packages allowed through the VPN in ONLY_SELECTED mode (`addAllowedApplication`).
 *
 * Android's full-tunnel VPN policy routing sends replies of every VPN-covered app back into
 * the TUN device, which breaks inbound LAN connections (DLNA/AirPlay/cast receivers, file
 * sharing, local remote-control services). Per-app exclusion is the only rootless way to let
 * those apps use the underlying Wi-Fi/Ethernet network for both listening and replies.
 */
object VpnBypassRules {
    const val MAX_PACKAGES = 128

    /**
     * Pre-seeded LAN-service apps verified on TV boxes (Dangbei cast / file manager, Aerial).
     * They are only applied when installed; missing packages are skipped at VPN start.
     * System packages sharing uid 1000 are deliberately not included because excluding that
     * shared UID would also exclude the Android system itself.
     */
    val RECOMMENDED_PACKAGES: List<String> = listOf(
        "com.dangbei.screencast",
        "com.tv.filemanager.os",
        "app.orchard.tv",
    )

    private val packageName = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")

    fun sanitize(values: Iterable<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in values) {
            if (out.size >= MAX_PACKAGES) break
            val pkg = raw.trim()
            if (pkg.length > 128 || !packageName.matches(pkg)) continue
            out.add(pkg)
        }
        return out.toList()
    }

    fun parseText(raw: String): List<String> =
        sanitize(raw.split('\n', '\r', ',', ';', ' ', '\t'))
}
