package com.vapk.desktop

import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileResolution
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Windows/desktop network-profile fingerprinting.
 *
 * Uses interface name + MAC + non-link-local subnets + default gateway. Virtual/loopback/VPN
 * adapters are ignored. Default gateways come from `route print -4` on Windows and
 * `ip route show default` elsewhere with a hard timeout; failures degrade to interface-only data.
 */
object DesktopNetworkProfile {
    private const val VERSION_TAG = "desktop-v1"
    private const val COMMAND_TIMEOUT_MS = 1500L
    private const val CACHE_TTL_MS = 2000L

    data class Snapshot(
        val interfaceName: String? = null,
        val mac: String? = null,
        val subnets: List<String> = emptyList(),
        val gateways: List<String> = emptyList(),
    )

    data class RouteEntry(
        val gateway: String,
        val interfaceName: String? = null,
        val interfaceAddress: String? = null,
    )

    private val cacheLock = Any()
    private var cachedAt = 0L
    private var cachedId: String? = null

    @Volatile
    private var lastConfirmedId: String? = null

    /** Pure mapping; never folds empty/unknown snapshot into DEFAULT_PROFILE_ID. */
    fun resolutionOf(snapshot: Snapshot?): ProfileResolution {
        if (snapshot == null) return ProfileResolution.NoNetwork()
        val empty = snapshot.interfaceName.isNullOrBlank() &&
            snapshot.subnets.all { it.isBlank() } &&
            snapshot.gateways.all { it.isBlank() }
        if (empty) return ProfileResolution.NoNetwork()
        val id = profileIdOf(snapshot)
        return if (id == NetworkProfile.DEFAULT_PROFILE_ID) {
            ProfileResolution.NoNetwork("no-usable-interface")
        } else {
            ProfileResolution.Resolved(id)
        }
    }

    fun lastConfirmedProfileId(): String? = lastConfirmedId

    fun resolveProfile(): ProfileResolution {
        val override = normalizeOverride(System.getenv("VAPK_NETWORK_PROFILE"))
        if (override != null) {
            lastConfirmedId = override
            return ProfileResolution.Resolved(override)
        }
        val snapshot = try {
            resolveSnapshot()
        } catch (t: Throwable) {
            return ProfileResolution.Failed(t.javaClass.simpleName)
        }
        val resolution = resolutionOf(snapshot)
        if (resolution is ProfileResolution.Resolved) lastConfirmedId = resolution.profileId
        return resolution
    }

    fun currentProfileId(): String {
        val override = normalizeOverride(System.getenv("VAPK_NETWORK_PROFILE"))
        if (override != null) return override
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = cachedId
            if (cached != null && now - cachedAt in 0..CACHE_TTL_MS) return cached
        }
        val resolved = resolveProfile()
        val id = when (resolved) {
            is ProfileResolution.Resolved -> resolved.profileId
            else -> lastConfirmedId ?: NetworkProfile.DEFAULT_PROFILE_ID
        }
        if (resolved is ProfileResolution.Resolved) {
            synchronized(cacheLock) {
                cachedAt = System.currentTimeMillis()
                cachedId = id
            }
        }
        return id
    }

    fun normalizeOverride(value: String?): String? =
        value?.trim()?.lowercase(Locale.ROOT)?.takeIf { NetworkProfile.isValidId(it) }

    /** Pure fingerprint builder (unit-testable). */
    fun profileIdOf(snapshot: Snapshot?): String {
        if (snapshot == null) return NetworkProfile.DEFAULT_PROFILE_ID
        val iface = snapshot.interfaceName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && !isIgnoredInterface(it) }
        val normalizedSubnets = snapshot.subnets
            .map { normalizeSubnetKey(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        val v4Subnets = normalizedSubnets.filter { it.substringBefore('/').length == 8 }
        val v6Subnets = normalizedSubnets.filter { it.substringBefore('/').length == 32 }
        val subnets = when {
            v4Subnets.isNotEmpty() -> v4Subnets
            v6Subnets.isNotEmpty() -> v6Subnets
            else -> normalizedSubnets
        }
        val gateways = snapshot.gateways.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().sorted()
        if (iface == null && subnets.isEmpty() && gateways.isEmpty()) {
            return NetworkProfile.DEFAULT_PROFILE_ID
        }
        val parts = ArrayList<String>()
        parts.add(VERSION_TAG)
        if (iface != null) parts.add(iface)
        // MAC is intentionally excluded: Windows Wi-Fi random hardware addresses would otherwise
        // rotate the profile on the same physical network. Android also fingerprints subnets only.
        parts.addAll(subnets)
        parts.addAll(gateways)
        if (parts.size <= 1) return NetworkProfile.DEFAULT_PROFILE_ID
        return NetworkProfile.idOf(*parts.toTypedArray())
    }

    fun isIgnoredInterface(name: String, displayName: String? = null): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (Regex("^lo\\d*$").matches(lower)) return true
        val ignoredPrefixes = listOf("tun", "tap", "ppp", "wg", "utun", "ipsec", "gif", "stf", "awdl", "llw")
        if (ignoredPrefixes.any { lower.startsWith(it) }) return true
        val display = displayName.orEmpty().trim().lowercase(Locale.ROOT)
        val vpnKeywords = listOf(
            "wireguard", "tailscale", "zerotier", "vpn", "wintun", "tap",
            "loopback", "virtualbox", "vmware", "hyper-v", "vethernet",
        )
        return vpnKeywords.any { keyword -> display.contains(keyword) || lower.contains(keyword) }
    }

    private data class InterfaceInfo(
        val name: String,
        val mac: String?,
        val subnets: List<String>,
        val addresses: Set<String>,
    )

    private fun resolveSnapshot(): Snapshot {
        val interfaces = enumerateInterfaces()
        if (interfaces.isEmpty()) return Snapshot()
        val routes = fetchDefaultRoutes() ?: throw java.io.IOException("failed to resolve default route")
        val matched = interfaces.map { info ->
            val route = routes.firstOrNull { route ->
                (route.interfaceName != null && route.interfaceName.equals(info.name, ignoreCase = true)) ||
                    (route.interfaceAddress != null && info.addresses.any { it.equals(route.interfaceAddress, ignoreCase = true) })
            }
            info to route
        }.sortedWith(
            compareBy<Pair<InterfaceInfo, RouteEntry?>> { it.second == null }
                .thenBy { it.first.name.lowercase(Locale.ROOT) },
        )
        val (primary, route) = matched.first()
        // Only use a default gateway when it belongs to the selected primary interface; if
        // route parsing failed or no interface matched, fall back to interface+MAC+subnet only.
        val gateways = route?.let { listOf(it.gateway) } ?: emptyList()
        return Snapshot(
            interfaceName = primary.name,
            mac = primary.mac,
            subnets = primary.subnets,
            gateways = gateways,
        )
    }

    private fun enumerateInterfaces(): List<InterfaceInfo> {
        val out = ArrayList<InterfaceInfo>()
        val all = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
        for (ni in all) {
            val name = runCatching { ni.name }.getOrNull() ?: continue
            val displayName = runCatching { ni.displayName }.getOrNull()
            if (isIgnoredInterface(name, displayName)) continue
            if (runCatching { ni.isLoopback }.getOrDefault(true)) continue
            if (runCatching { ni.isVirtual }.getOrDefault(true)) continue
            if (runCatching { !ni.isUp }.getOrDefault(true)) continue
            val mac = runCatching {
                ni.hardwareAddress?.takeIf { it.isNotEmpty() }?.joinToString("") { b ->
                    "%02x".format(Locale.ROOT, b.toInt() and 0xFF)
                }
            }.getOrNull()
            val subnets = LinkedHashSet<String>()
            val addresses = LinkedHashSet<String>()
            runCatching { ni.interfaceAddresses }.getOrNull().orEmpty().forEach { ia ->
                val address = ia.address ?: return@forEach
                if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress) return@forEach
                addresses.add(address.hostAddress?.lowercase(Locale.ROOT) ?: return@forEach)
                val prefix = ia.networkPrefixLength.toInt()
                val normalizedPrefix = when {
                    address.address.size == 16 && prefix > 64 -> 64
                    else -> prefix
                }
                NetworkProfile.subnetKey(address.address, normalizedPrefix)
                    ?.let(subnets::add)
            }
            if (addresses.isEmpty()) continue
            out.add(
                InterfaceInfo(
                    name = name,
                    mac = mac,
                    subnets = subnets.sorted(),
                    addresses = addresses,
                ),
            )
        }
        return out
    }

    private fun fetchDefaultRoutes(): List<RouteEntry>? {
        val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        val output = if (os.contains("win")) {
            runCommand("route", "print", "-4")
        } else {
            runCommand("ip", "route", "show", "default")
        } ?: return null
        return if (os.contains("win")) {
            parseWindowsRoutePrint(output)
        } else {
            parseIpRouteDefault(output)
        }
    }

    private fun runCommand(vararg command: String): String? {
        var process: Process? = null
        return try {
            val started = ProcessBuilder(*command)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            process = started
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    started.inputStream.bufferedReader().use { input ->
                        val buffer = CharArray(4096)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            synchronized(output) { output.append(buffer, 0, read) }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = started.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) {
                started.destroyForcibly()
                return null
            }
            runCatching { reader.join(200) }
            synchronized(output) { output.toString() }
        } catch (_: Throwable) {
            runCatching { process?.destroyForcibly() }
            null
        }
    }

    /**
     * Parses `route print -4` default rows:
     * `0.0.0.0    0.0.0.0    192.168.1.1    192.168.1.23    25`
     * The fourth column is the local interface address; rows without a numeric gateway are skipped.
     */
    fun parseWindowsRoutePrint(output: String): List<RouteEntry> {
        val out = ArrayList<RouteEntry>()
        output.lineSequence().forEach { line ->
            val tokens = line.trim().split(Regex("\\s+"))
            if (tokens.size < 4) return@forEach
            if (tokens[0] != "0.0.0.0" || tokens[1] != "0.0.0.0") return@forEach
            val gateway = tokens[2].takeIf { isIpLiteral(it) } ?: return@forEach
            val ifaceAddress = tokens[3].takeIf { isIpLiteral(it) }
            out.add(RouteEntry(gateway = gateway, interfaceAddress = ifaceAddress))
        }
        return out.distinct()
    }

    /**
     * Parses `ip route show default` rows, e.g.
     * `default via 192.168.1.1 dev wlan0 proto dhcp ...`
     */
    fun parseIpRouteDefault(output: String): List<RouteEntry> {
        val out = ArrayList<RouteEntry>()
        output.lineSequence().forEach { line ->
            val tokens = line.trim().split(Regex("\\s+"))
            if (tokens.firstOrNull() != "default") return@forEach
            val viaIndex = tokens.indexOf("via")
            if (viaIndex < 0 || viaIndex + 1 >= tokens.size) return@forEach
            val gateway = tokens[viaIndex + 1].takeIf { isIpLiteral(it) } ?: return@forEach
            val devIndex = tokens.indexOf("dev")
            val dev = if (devIndex >= 0 && devIndex + 1 < tokens.size) tokens[devIndex + 1] else null
            out.add(RouteEntry(gateway = gateway, interfaceName = dev))
        }
        return out.distinct()
    }

    /**
     * Normalizes IPv6 host-level prefixes (e.g. rotating temporary /128 addresses) to the
     * network /64 prefix so privacy-address rotation does not produce a new profile id.
     */
    fun normalizeSubnetKey(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return ""
        val slash = trimmed.indexOf('/')
        if (slash <= 0) return trimmed
        val hex = trimmed.substring(0, slash)
        val prefix = trimmed.substring(slash + 1).toIntOrNull() ?: return trimmed
        if (hex.length == 32 && hex.all { it in '0'..'9' || it in 'a'..'f' } && prefix in 65..128) {
            return hex.take(16).padEnd(32, '0') + "/64"
        }
        return trimmed
    }

    fun isIpLiteral(value: String): Boolean {
        val v = value.trim().substringBefore('%')
        if (v.isEmpty()) return false
        if (v.contains(':')) {
            // Multiple colons make this an IPv6 literal; validate without DNS resolution.
            if (v.count { it == ':' } < 2) return false
            if (!v.matches(Regex("^[0-9a-fA-F:.]+$"))) return false
            return runCatching { InetAddress.getByName(v).address.size == 16 }.getOrDefault(false)
        }
        val parts = v.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }
}
