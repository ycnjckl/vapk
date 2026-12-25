package com.vapk.tv.net

import android.content.Context
import com.vapk.core.net.IpLocationPersistence
import com.vapk.core.net.IpLocationService
import org.json.JSONObject

/**
 * Android adapter around the shared core IpLocationService. Only SharedPreferences cache
 * persistence stays platform-specific.
 */
object IpLocationResolver {
    private const val PREFS = "vapk_ip_geo_v2"
    private const val KEY_CACHE = "cache"

    @Volatile private var service: IpLocationService? = null

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val persistence = object : IpLocationPersistence {
            override fun load(): Map<String, String> {
                val out = HashMap<String, String>()
                runCatching {
                    val o = JSONObject(p.getString(KEY_CACHE, "{}") ?: "{}")
                    o.keys().forEach { k -> out[k] = o.optString(k, "") }
                }
                return out
            }

            override fun save(cache: Map<String, String>) {
                val o = JSONObject()
                cache.forEach { (k, v) -> runCatching { o.put(k, v) } }
                p.edit().putString(KEY_CACHE, o.toString()).apply()
            }
        }
        service = IpLocationService(persistence)
    }

    fun countryName(code: String): String = IpLocationService.localizedCountry(code)

    fun cached(ip: String): String? = service?.cached(ip)

    fun resolveAsync(ips: Collection<String>, onUpdated: () -> Unit) {
        service?.resolveAsync(ips, onUpdated)
    }
}
