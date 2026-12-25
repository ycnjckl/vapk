package com.vapk.core.net

import com.vapk.core.config.SimpleJson
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

interface IpLocationPersistence {
    fun load(): Map<String, String>
    fun save(cache: Map<String, String>)
}

/**
 * Resolves server IPs to a human-readable country/region/city/ISP label. Shared by Android and
 * Windows; the platform only supplies cache persistence.
 */
class IpLocationService(
    private val persistence: IpLocationPersistence,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "vapk-geoip").apply { isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val retryAfter = ConcurrentHashMap<String, Long>()
    private val memoryCache = ConcurrentHashMap<String, String>()

    init {
        runCatching { memoryCache.putAll(persistence.load()) }
    }

    fun countryName(code: String): String = localizedCountry(code)

    /** Cached label, or null when this IP has not been resolved yet. */
    fun cached(ip: String): String? = memoryCache[ip]?.takeIf { it.isNotBlank() }

    /**
     * Resolve missing IPs in the background; [onUpdated] is invoked once after the batch when at
     * least one new label became available.
     */
    fun resolveAsync(ips: Collection<String>, onUpdated: () -> Unit) {
        val now = clock()
        val pending = ips.filter { ip ->
            ip.isNotBlank() &&
                cached(ip) == null &&
                (retryAfter[ip] ?: 0L) <= now &&
                inFlight.add(ip)
        }
        if (pending.isEmpty()) return
        executor.execute {
            var changed = false
            for (ip in pending) {
                try {
                    val label = fetchIpWhois(ip) ?: fetchIpInfo(ip) ?: fetchIpApi(ip)
                    if (!label.isNullOrBlank()) {
                        memoryCache[ip] = label
                        changed = true
                    } else {
                        retryAfter[ip] = clock() + 60_000L
                    }
                } catch (_: Throwable) {
                    retryAfter[ip] = clock() + 60_000L
                } finally {
                    inFlight.remove(ip)
                }
            }
            if (changed) {
                runCatching { persistence.save(memoryCache.toMap()) }
                runCatching { onUpdated() }
            }
        }
    }

    private fun fetchIpWhois(ip: String): String? {
        val conn = (URL("https://ipwho.is/$ip?lang=zh-CN").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4500
            readTimeout = 4500
            requestMethod = "GET"
            setRequestProperty("User-Agent", "vapk/0.1")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { BufferedReader(InputStreamReader(it)).readText() }
            val o = SimpleJson.parseObject(body) ?: return null
            if (!SimpleJson.optBoolean(o, "success")) return null
            val country = SimpleJson.optString(o, "country")
            val region = SimpleJson.optString(o, "region")
            val city = SimpleJson.optString(o, "city")
            val connObj = o["connection"] as? Map<*, *>
            @Suppress("UNCHECKED_CAST")
            val connMap = connObj as? Map<String, Any?>
            val isp = (SimpleJson.optString(connMap, "isp").ifBlank { SimpleJson.optString(connMap, "org") }).trim()
            val parts = ArrayList<String>()
            if (country.isNotBlank()) parts.add(country)
            if (region.isNotBlank()) parts.add(region)
            if (city.isNotBlank() && !parts.contains(city)) parts.add(city)
            if (isp.isNotBlank()) parts.add(isp)
            return parts.joinToString(" · ").ifBlank { null }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun fetchIpInfo(ip: String): String? {
        val conn = (URL("https://ipinfo.io/$ip/json").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4500
            readTimeout = 4500
            requestMethod = "GET"
            setRequestProperty("User-Agent", "vapk/0.1")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { BufferedReader(InputStreamReader(it)).readText() }
            val o = SimpleJson.parseObject(body) ?: return null
            val country = SimpleJson.optString(o, "country")
            val region = SimpleJson.optString(o, "region")
            val city = SimpleJson.optString(o, "city")
            val org = SimpleJson.optString(o, "org").replace(Regex("^AS\\d+\\s+"), "")
            if (country.isEmpty() && city.isEmpty() && org.isEmpty()) return null
            val parts = ArrayList<String>()
            parts.add(countryZh[country.uppercase()] ?: country)
            if (city.isNotBlank()) parts.add(city)
            if (region.isNotBlank() && !region.equals(city, ignoreCase = true)) parts.add(region)
            if (org.isNotBlank()) parts.add(org)
            val label = parts.filter { it.isNotBlank() }.joinToString(" · ")
            val anycast = SimpleJson.optBoolean(o, "anycast")
            return if (anycast) "$label · Anycast" else label
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun fetchIpApi(ip: String): String? {
        val conn = (URL("http://ip-api.com/json/$ip?lang=zh-CN&fields=status,country,regionName,city,isp").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4500
            readTimeout = 4500
            requestMethod = "GET"
            setRequestProperty("User-Agent", "vapk/0.1")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { BufferedReader(InputStreamReader(it)).readText() }
            val o = SimpleJson.parseObject(body) ?: return null
            if (SimpleJson.optString(o, "status") != "success") return null
            val parts = listOf(
                SimpleJson.optString(o, "country"),
                SimpleJson.optString(o, "regionName"),
                SimpleJson.optString(o, "city"),
                SimpleJson.optString(o, "isp"),
            ).filter { it.isNotBlank() }
            return parts.joinToString(" · ").ifBlank { null }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    companion object {
        fun localizedCountry(code: String): String {
            val key = code.trim().uppercase()
            return countryZh[key] ?: code.trim()
        }

        private val countryZh = mapOf(
            "US" to "美国", "HK" to "中国香港", "TW" to "中国台湾", "SG" to "新加坡", "JP" to "日本",
            "KR" to "韩国", "CN" to "中国", "GB" to "英国", "DE" to "德国", "FR" to "法国",
            "NL" to "荷兰", "CA" to "加拿大", "AU" to "澳大利亚", "RU" to "俄罗斯", "IN" to "印度",
            "BR" to "巴西", "IT" to "意大利", "ES" to "西班牙", "SE" to "瑞典", "CH" to "瑞士",
            "FI" to "芬兰", "NO" to "挪威", "DK" to "丹麦", "IE" to "爱尔兰", "PL" to "波兰",
            "TR" to "土耳其", "AE" to "阿联酋", "SA" to "沙特阿拉伯", "IL" to "以色列", "TH" to "泰国",
            "VN" to "越南", "MY" to "马来西亚", "ID" to "印度尼西亚", "PH" to "菲律宾", "NZ" to "新西兰",
            "ZA" to "南非", "AR" to "阿根廷", "MX" to "墨西哥", "AT" to "奥地利", "BE" to "比利时",
            "CZ" to "捷克", "GR" to "希腊", "PT" to "葡萄牙", "RO" to "罗马尼亚", "UA" to "乌克兰",
        )
    }
}
