package com.vapk.tv.net

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Resolves IP addresses to a human-readable source region (country/city/ISP) for manual node
 * selection. Results are cached in SharedPreferences so the node list can render instantly and
 * only new server IPs trigger network lookups.
 */
object IpLocationResolver {
    private const val PREFS = "vapk_ip_geo_v2"
    private const val KEY_CACHE = "cache"

    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "vapk-geoip").apply { isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val retryAfter = ConcurrentHashMap<String, Long>()
    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile private var memoryCache: MutableMap<String, String> = ConcurrentHashMap()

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

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val loaded = HashMap<String, String>()
        runCatching {
            val o = JSONObject(p.getString(KEY_CACHE, "{}") ?: "{}")
            o.keys().forEach { k -> loaded[k] = o.optString(k, "") }
        }
        memoryCache = ConcurrentHashMap(loaded)
    }

    fun countryName(code: String): String {
        val key = code.trim().uppercase()
        return countryZh[key] ?: code.trim()
    }

    /** Cached label, or null when this IP has not been resolved yet. */
    fun cached(ip: String): String? = memoryCache[ip]?.takeIf { it.isNotBlank() }

    /**
     * Resolve missing IPs in the background; [onUpdated] is invoked once after the batch when at
     * least one new label became available.
     */
    fun resolveAsync(ips: Collection<String>, onUpdated: () -> Unit) {
        val now = System.currentTimeMillis()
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
                        retryAfter[ip] = System.currentTimeMillis() + 60_000L
                    }
                } catch (_: Throwable) {
                    retryAfter[ip] = System.currentTimeMillis() + 60_000L
                } finally {
                    inFlight.remove(ip)
                }
            }
            if (changed) persistCache()
            if (changed) runCatching { onUpdated() }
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
            val o = JSONObject(body)
            if (!o.optBoolean("success", false)) return null
            val country = o.optString("country").trim()
            val region = o.optString("region").trim()
            val city = o.optString("city").trim()
            val connObj = o.optJSONObject("connection")
            val isp = (connObj?.optString("isp") ?: connObj?.optString("org") ?: "").trim()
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
            val o = JSONObject(body)
            val country = o.optString("country").trim()
            val region = o.optString("region").trim()
            val city = o.optString("city").trim()
            val org = o.optString("org").trim().replace(Regex("^AS\\d+\\s+"), "")
            if (country.isEmpty() && city.isEmpty() && org.isEmpty()) return null
            val parts = ArrayList<String>()
            parts.add(countryZh[country.uppercase()] ?: country.ifBlank { "" })
            if (city.isNotBlank()) parts.add(city)
            if (region.isNotBlank() && !region.equals(city, ignoreCase = true)) parts.add(region)
            if (org.isNotBlank()) parts.add(org)
            val label = parts.filter { it.isNotBlank() }.joinToString(" · ")
            val anycast = o.optBoolean("anycast", false)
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
            val o = JSONObject(body)
            if (o.optString("status") != "success") return null
            val parts = listOf(
                o.optString("country").trim(),
                o.optString("regionName").trim(),
                o.optString("city").trim(),
                o.optString("isp").trim(),
            ).filter { it.isNotBlank() }
            return parts.joinToString(" · ").ifBlank { null }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun persistCache() {
        val p = prefs ?: return
        val o = JSONObject()
        memoryCache.forEach { (k, v) -> runCatching { o.put(k, v) } }
        p.edit().putString(KEY_CACHE, o.toString()).apply()
    }
}
