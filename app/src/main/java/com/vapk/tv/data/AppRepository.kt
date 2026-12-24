package com.vapk.tv.data

import android.content.Context
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.model.UserAgentMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class AppPreferences(
    val autoStart: Boolean = true,
    val autoConnect: Boolean = true,
    val autoSelect: Boolean = true,
    /** Full refresh/speed-test interval while connected (and stale threshold on reconnect/foreground). */
    val refreshIntervalMinutes: Int = 60,
    /** Sustained-probe concurrency (1..3). Quick screening is always fixed at 4-way parallel. */
    val testConcurrency: Int = 3,
    val speedTestBytes: Int = 1_048_576,
    // edgetunnel Worker intercepts cp.cloudflare.com / speed.cloudflare.com with a synthetic 204.
    // The Worker's local shortcut only understands plaintext HTTP; using HTTPS here makes Xray
    // send a TLS ClientHello that the shortcut cannot parse, so every edgetunnel latency probe
    // stalls until timeout. Plain HTTP works for both edgetunnel and normal proxies (JMS).
    val latencyTestUrl: String = "http://cp.cloudflare.com/generate_204",
    // Never use speed.cloudflare.com here: edgetunnel's local speed-test shortcut returns no body.
    // Small 65KB samples overestimate burst bandwidth and selected nodes that stalled video; use a
    // 1MB real file so the score reflects sustained throughput. (gstatic gallery/4.jpg failed on phone.)
    val speedTestUrl: String = "https://proof.ovh.net/files/1Mb.dat",
    // jsDelivr mirror avoids raw.githubusercontent.com timeouts observed on phone networks.
    val gfwlistUrl: String = "https://cdn.jsdelivr.net/gh/gfwlist/gfwlist@master/gfwlist.txt",
    // GitHub Releases redirect and raw.githubusercontent.com both timed out on phone tests;
    // jsDelivr serves the same release-branch dlc.dat quickly.
    val geositeUrl: String = "https://cdn.jsdelivr.net/gh/v2fly/domain-list-community@release/dlc.dat",
)

data class StoredScore(
    val nodeKey: String,
    val nodeName: String,
    val speedMbps: Double,
    val latencyMs: Long,
    val successRate: Double,
    val score: Double,
    val label: String,
    val speedGrade: String,
    val latencyGrade: String,
    val eligible: Boolean,
    val reason: String,
    val timestamp: Long,
    val stable: Boolean = false,
)

object AppRepository {
    private const val LEGACY_LATENCY_TEST_URL_2 = "https://www.gstatic.com/generate_204"
    private const val LEGACY_LATENCY_TEST_URL_3 = "https://cp.cloudflare.com/generate_204"
    private const val LEGACY_SPEED_TEST_URL = "https://www.gstatic.com/webp/gallery/4.jpg"
    private const val LEGACY_SPEED_TEST_BYTES = 257_056
    private const val INTERIM_SPEED_TEST_URL = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
    private const val INTERIM_SPEED_TEST_BYTES = 65_324
    private const val LEGACY_GEOSITE_URL = "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat"
    private const val LEGACY_GEOSITE_RAW_URL = "https://raw.githubusercontent.com/v2fly/domain-list-community/release/dlc.dat"
    private const val LEGACY_GFWLIST_URL = "https://raw.githubusercontent.com/gfwlist/gfwlist/master/gfwlist.txt"
    private const val PREFS = "vapk_prefs"
    private const val KEY_SUBS = "subscriptions"
    private const val KEY_ACTIVE_SUB = "active_subscription"
    private const val KEY_PREFS = "app_preferences"
    private const val KEY_POOL_PREFIX = "pool_"
    private const val KEY_SCORES_PREFIX = "scores_"
    private const val KEY_MANUAL_NODE_PREFIX = "manual_node_"
    private const val KEY_RULE_UPDATED = "rule_updated_at"
    private const val KEY_LAST_UPDATE_PREFIX = "last_update_"
    private const val KEY_LAST_GOOD_PREFIX = "last_good_"
    private const val KEY_REFRESH_COUNT_MIGRATED = "refresh_count_v2_migrated"
    // v2 marker was briefly written before the migrated value itself was persisted; use a fresh
    // marker so devices that ran that build still migrate 120 -> 60 once and save it.
    private const val KEY_REFRESH_INTERVAL_MIGRATED = "refresh_interval_v3_migrated"
    private const val KEY_TEST_CONCURRENCY_MIGRATED = "test_concurrency_v2_migrated"
    private const val KEY_AUTO_START_MIGRATED = "auto_start_v2_migrated"

    private lateinit var appContext: Context
    private lateinit var prefs: android.content.SharedPreferences

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun context(): Context = appContext

    @Synchronized
    fun loadPreferences(): AppPreferences {
        val raw = prefs.getString(KEY_PREFS, null) ?: return AppPreferences()
        return try {
            val o = JSONObject(raw)
            val defaults = AppPreferences()
            val storedSpeedUrl = o.optString("speedTestUrl", defaults.speedTestUrl)
            val storedBytes = o.optInt("speedTestBytes", defaults.speedTestBytes)
            // Migrate the old defaults that failed through edgetunnel on real phone tests.
            val legacySpeed = storedSpeedUrl == LEGACY_SPEED_TEST_URL ||
                storedSpeedUrl == INTERIM_SPEED_TEST_URL
            val legacyBytes = storedBytes == LEGACY_SPEED_TEST_BYTES ||
                storedBytes == INTERIM_SPEED_TEST_BYTES
            val speedUrl = if (legacySpeed) defaults.speedTestUrl else storedSpeedUrl
            val speedBytes = if (legacySpeed && legacyBytes) defaults.speedTestBytes else storedBytes
            val storedLatency = o.optString("latencyTestUrl", defaults.latencyTestUrl)
            val latencyUrl = if (storedLatency == LEGACY_LATENCY_TEST_URL_2 || storedLatency == LEGACY_LATENCY_TEST_URL_3) {
                defaults.latencyTestUrl
            } else storedLatency
            val storedGfw = o.optString("gfwlistUrl", defaults.gfwlistUrl)
            val gfwlistUrl = if (storedGfw == LEGACY_GFWLIST_URL) defaults.gfwlistUrl else storedGfw
            val storedGeosite = o.optString("geositeUrl", defaults.geositeUrl)
            val geositeUrl = if (storedGeosite == LEGACY_GEOSITE_URL || storedGeosite == LEGACY_GEOSITE_RAW_URL) defaults.geositeUrl else storedGeosite
            var storedInterval = o.optInt("refreshIntervalMinutes", defaults.refreshIntervalMinutes)
            var storedConcurrency = o.optInt("testConcurrency", defaults.testConcurrency)
            var storedAutoStart = o.optBoolean("autoStart", defaults.autoStart)
            var prefsMigrated = false
            if (!prefs.getBoolean(KEY_REFRESH_INTERVAL_MIGRATED, false)) {
                // Old default was 120 minutes; migrate it once to the new 60-minute schedule.
                if (storedInterval == 120) storedInterval = defaults.refreshIntervalMinutes
                prefsMigrated = true
            }
            if (!prefs.getBoolean(KEY_TEST_CONCURRENCY_MIGRATED, false)) {
                // Old default was serial (1); real parallel tests showed 2-3 sustained probes keep
                // ranking accurate while cutting refresh time substantially, so migrate default 1 -> 3.
                if (storedConcurrency == 1) storedConcurrency = defaults.testConcurrency
                prefsMigrated = true
            }
            if (!prefs.getBoolean(KEY_AUTO_START_MIGRATED, false)) {
                // TV installs should come up with the proxy auto-started after boot by default;
                // users can still turn it off explicitly in Settings afterwards.
                storedAutoStart = defaults.autoStart
                prefsMigrated = true
            }
            val result = AppPreferences(
                autoStart = storedAutoStart,
                autoConnect = o.optBoolean("autoConnect", true),
                autoSelect = o.optBoolean("autoSelect", true),
                refreshIntervalMinutes = storedInterval.coerceIn(30, 1440),
                testConcurrency = storedConcurrency.coerceIn(1, 3),
                speedTestBytes = speedBytes.coerceIn(20_000, 20_000_000),
                latencyTestUrl = latencyUrl,
                speedTestUrl = speedUrl,
                gfwlistUrl = gfwlistUrl,
                geositeUrl = geositeUrl,
            )
            if (prefsMigrated) {
                // Persist migrated values immediately, otherwise the markers would make the next
                // load read the old stored numbers again.
                savePreferences(result)
            }
            result
        } catch (_: Exception) {
            AppPreferences()
        }
    }

    @Synchronized
    fun savePreferences(p: AppPreferences) {
        val o = JSONObject()
            .put("autoStart", p.autoStart)
            .put("autoConnect", p.autoConnect)
            .put("autoSelect", p.autoSelect)
            .put("refreshIntervalMinutes", p.refreshIntervalMinutes)
            .put("testConcurrency", p.testConcurrency)
            .put("speedTestBytes", p.speedTestBytes)
            .put("latencyTestUrl", p.latencyTestUrl)
            .put("speedTestUrl", p.speedTestUrl)
            .put("gfwlistUrl", p.gfwlistUrl)
            .put("geositeUrl", p.geositeUrl)
        prefs.edit()
            .putString(KEY_PREFS, o.toString())
            .putBoolean(KEY_REFRESH_INTERVAL_MIGRATED, true)
            .putBoolean(KEY_TEST_CONCURRENCY_MIGRATED, true)
            .putBoolean(KEY_AUTO_START_MIGRATED, true)
            .apply()
    }

    @Synchronized
    fun loadSubscriptions(): List<SubscriptionConfig> {
        val raw = prefs.getString(KEY_SUBS, null) ?: return emptyList()
        val list = try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> decodeSubscription(arr.optJSONObject(i)) }
        } catch (_: Exception) {
            emptyList()
        }
        if (!prefs.getBoolean(KEY_REFRESH_COUNT_MIGRATED, false)) {
            // Old default was 3 refreshes per round; the persistent pool design now uses 1 fetch
            // per round and accumulates best nodes across rounds.
            val migrated = list.map { if (it.refreshCount == 3) it.copy(refreshCount = 1) else it }
            prefs.edit().putBoolean(KEY_REFRESH_COUNT_MIGRATED, true).apply()
            if (migrated != list) saveSubscriptions(migrated)
            return migrated
        }
        return list
    }

    @Synchronized
    fun saveSubscriptions(list: List<SubscriptionConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodeSubscription(it)) }
        prefs.edit().putString(KEY_SUBS, arr.toString()).apply()
    }

    @Synchronized
    fun addSubscription(config: SubscriptionConfig) {
        saveSubscriptions(loadSubscriptions() + config)
    }

    @Synchronized
    fun upsertSubscription(config: SubscriptionConfig) {
        val list = loadSubscriptions().toMutableList()
        val idx = list.indexOfFirst { it.id == config.id }
        if (idx >= 0) list[idx] = config else list.add(config)
        saveSubscriptions(list)
    }

    @Synchronized
    fun deleteSubscription(id: String) {
        saveSubscriptions(loadSubscriptions().filterNot { it.id == id })
        prefs.edit()
            .remove(KEY_POOL_PREFIX + id)
            .remove(KEY_SCORES_PREFIX + id)
            .remove(KEY_MANUAL_NODE_PREFIX + id)
            .remove(KEY_LAST_UPDATE_PREFIX + id)
            .remove(KEY_LAST_GOOD_PREFIX + id)
            .apply()
        File(appContext.filesDir, "pool_$id.json").delete()
        if (getActiveSubscriptionId() == id) setActiveSubscriptionId(loadSubscriptions().firstOrNull { it.enabled }?.id ?: loadSubscriptions().firstOrNull()?.id)
    }

    @Synchronized
    fun loadSubscriptionById(id: String): SubscriptionConfig? = loadSubscriptions().firstOrNull { it.id == id }

    fun getActiveSubscriptionId(): String? = prefs.getString(KEY_ACTIVE_SUB, null)

    fun setActiveSubscriptionId(id: String?) {
        prefs.edit().apply {
            if (id == null) remove(KEY_ACTIVE_SUB) else putString(KEY_ACTIVE_SUB, id)
        }.apply()
    }

    @Synchronized
    fun activeSubscription(): SubscriptionConfig? {
        val list = loadSubscriptions().filter { it.enabled }
        if (list.isEmpty()) return null
        val id = getActiveSubscriptionId()
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    private fun poolFile(subscriptionId: String): File = File(appContext.filesDir, "pool_$subscriptionId.json")

    @Synchronized
    fun loadPool(subscriptionId: String): CandidatePool? {
        val file = poolFile(subscriptionId)
        val raw = when {
            file.exists() -> runCatching { file.readText() }.getOrNull()
            else -> prefs.getString(KEY_POOL_PREFIX + subscriptionId, null)
        } ?: return null
        return try {
            decodePool(JSONObject(raw))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun savePool(subscriptionId: String, pool: CandidatePool) {
        val text = encodePool(pool).toString()
        val target = poolFile(subscriptionId)
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        // Remove legacy oversized SharedPreferences value if present.
        prefs.edit().remove(KEY_POOL_PREFIX + subscriptionId).apply()
    }

    /**
     * Removes nodes that failed a live health check from the persisted curated pool and marks
     * their scores ineligible, so the successful fallback node becomes rank #1 in the UI and
     * remains first in the next startup/fallback order.
     */
    @Synchronized
    fun demoteNodes(subscriptionId: String, failedKeys: Set<String>, reason: String = "健康检查失败，已移出优选池") {
        if (failedKeys.isEmpty()) return
        val now = System.currentTimeMillis()
        val scores = loadScores(subscriptionId)
        if (scores.isNotEmpty()) {
            saveScores(subscriptionId, scores.map { s ->
                if (s.nodeKey in failedKeys) {
                    s.copy(eligible = false, score = 0.0, stable = false, reason = reason, timestamp = now)
                } else s
            })
        }
        val pool = loadPool(subscriptionId) ?: return
        val remaining = pool.nodes.filterNot { it.uniqueKey() in failedKeys }
        if (remaining.isNotEmpty() && remaining.size != pool.nodes.size) {
            savePool(subscriptionId, pool.copy(nodes = remaining))
        }
    }

    @Synchronized
    fun loadScores(subscriptionId: String): List<StoredScore> {
        val raw = prefs.getString(KEY_SCORES_PREFIX + subscriptionId, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                StoredScore(
                    nodeKey = o.optString("nodeKey"),
                    nodeName = o.optString("nodeName"),
                    speedMbps = o.optDouble("speedMbps", 0.0),
                    latencyMs = o.optLong("latencyMs", -1),
                    successRate = o.optDouble("successRate", 0.0),
                    score = o.optDouble("score", 0.0),
                    label = o.optString("label"),
                    speedGrade = o.optString("speedGrade"),
                    latencyGrade = o.optString("latencyGrade"),
                    eligible = o.optBoolean("eligible", false),
                    reason = o.optString("reason"),
                    timestamp = o.optLong("timestamp", 0),
                    stable = o.optBoolean("stable", false),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveScores(subscriptionId: String, scores: List<StoredScore>) {
        val arr = JSONArray()
        scores.forEach { s ->
            arr.put(JSONObject()
                .put("nodeKey", s.nodeKey)
                .put("nodeName", s.nodeName)
                .put("speedMbps", s.speedMbps)
                .put("latencyMs", s.latencyMs)
                .put("successRate", s.successRate)
                .put("score", s.score)
                .put("label", s.label)
                .put("speedGrade", s.speedGrade)
                .put("latencyGrade", s.latencyGrade)
                .put("eligible", s.eligible)
                .put("reason", s.reason)
                .put("timestamp", s.timestamp)
                .put("stable", s.stable))
        }
        prefs.edit().putString(KEY_SCORES_PREFIX + subscriptionId, arr.toString()).apply()
    }

    @Synchronized
    fun getManualNodeKey(subscriptionId: String): String? = prefs.getString(KEY_MANUAL_NODE_PREFIX + subscriptionId, null)

    @Synchronized
    fun setManualNodeKey(subscriptionId: String, key: String?) {
        prefs.edit().apply {
            if (key == null) remove(KEY_MANUAL_NODE_PREFIX + subscriptionId)
            else putString(KEY_MANUAL_NODE_PREFIX + subscriptionId, key)
        }.apply()
    }

    @Synchronized
    fun getLastGoodNodeKey(subscriptionId: String): String? =
        prefs.getString(KEY_LAST_GOOD_PREFIX + subscriptionId, null)

    @Synchronized
    fun setLastGoodNodeKey(subscriptionId: String, key: String?) {
        prefs.edit().apply {
            if (key == null) remove(KEY_LAST_GOOD_PREFIX + subscriptionId)
            else putString(KEY_LAST_GOOD_PREFIX + subscriptionId, key)
        }.apply()
    }

    @Synchronized
    fun setLastUpdate(subscriptionId: String, timestamp: Long) {
        prefs.edit().putLong(KEY_LAST_UPDATE_PREFIX + subscriptionId, timestamp).apply()
    }

    fun getLastUpdate(subscriptionId: String): Long? =
        prefs.getLong(KEY_LAST_UPDATE_PREFIX + subscriptionId, 0L).takeIf { it > 0L }

    fun setRuleUpdatedAt(timestamp: Long) {
        prefs.edit().putLong(KEY_RULE_UPDATED, timestamp).apply()
    }

    fun getRuleUpdatedAt(): Long = prefs.getLong(KEY_RULE_UPDATED, 0L)

    private fun todayKey(): String = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    @Synchronized
    fun getTestBytesUsedToday(subscriptionId: String): Long {
        val date = prefs.getString("test_date_$subscriptionId", null)
        if (date != todayKey()) return 0L
        return prefs.getLong("test_bytes_$subscriptionId", 0L)
    }

    @Synchronized
    fun addTestBytesUsedToday(subscriptionId: String, bytes: Long) {
        val today = todayKey()
        val used = getTestBytesUsedToday(subscriptionId)
        prefs.edit()
            .putString("test_date_$subscriptionId", today)
            .putLong("test_bytes_$subscriptionId", used + bytes.coerceAtLeast(0L))
            .apply()
    }

    fun gfwlistFile(): File = File(appContext.filesDir, "gfwlist.txt")
    fun geositeFile(): File = File(appContext.filesDir, "geosite.dat")

    fun readGfwlist(): String {
        val file = gfwlistFile()
        if (file.exists()) {
            runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return runCatching {
            appContext.assets.open("gfwlist.txt").bufferedReader().use { it.readText() }
        }.getOrDefault("")
    }

    fun encodeSubscription(c: SubscriptionConfig): JSONObject = JSONObject()
        .put("id", c.id)
        .put("name", c.name)
        .put("url", c.url)
        .put("enabled", c.enabled)
        .put("refreshCount", c.refreshCount)
        .put("updateIntervalHours", c.updateIntervalHours)
        .put("ruleMode", c.ruleMode.name)
        .put("preserveProviderRules", c.preserveProviderRules)
        .put("quotaLimited", c.quotaLimited)
        .put("dailyTestBudgetMb", c.dailyTestBudgetMb)
        .put("userAgentMode", c.userAgentMode.name)
        .put("customUserAgent", c.customUserAgent ?: JSONObject.NULL)
        .put("downloadViaProxy", c.downloadViaProxy)
        .put("lastUpdatedAt", c.lastUpdatedAt ?: JSONObject.NULL)

    private fun decodeSubscription(o: JSONObject?): SubscriptionConfig? {
        if (o == null) return null
        val url = o.optString("url")
        if (url.isBlank()) return null
        return SubscriptionConfig(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name").ifBlank { "Subscription" },
            url = url,
            enabled = o.optBoolean("enabled", true),
            refreshCount = o.optInt("refreshCount", 1),
            updateIntervalHours = o.optInt("updateIntervalHours", 12),
            ruleMode = runCatching { RuleMode.valueOf(o.optString("ruleMode", RuleMode.GFWLIST_GEOSITE.name)) }
                .getOrDefault(RuleMode.GFWLIST_GEOSITE),
            preserveProviderRules = o.optBoolean("preserveProviderRules", true),
            quotaLimited = o.optBoolean("quotaLimited", false),
            dailyTestBudgetMb = o.optInt("dailyTestBudgetMb", 50),
            userAgentMode = runCatching { UserAgentMode.valueOf(o.optString("userAgentMode", UserAgentMode.AUTO.name)) }
                .getOrDefault(UserAgentMode.AUTO),
            customUserAgent = o.optString("customUserAgent").takeIf { it.isNotBlank() && it != "null" },
            downloadViaProxy = o.optBoolean("downloadViaProxy", false),
            lastUpdatedAt = if (o.isNull("lastUpdatedAt")) null else o.optLong("lastUpdatedAt"),
        )
    }

    private fun encodePool(pool: CandidatePool): JSONObject {
        val nodes = JSONArray()
        pool.nodes.forEach { n ->
            nodes.put(encodeNode(n))
        }
        val groups = JSONArray()
        pool.groups.forEach { g ->
            groups.put(JSONObject()
                .put("name", g.name)
                .put("type", g.type)
                .put("proxies", JSONArray(g.proxies))
                .put("use", JSONArray(g.use))
                .put("url", g.url ?: JSONObject.NULL)
                .put("interval", g.interval ?: JSONObject.NULL)
                .put("tolerance", g.tolerance ?: JSONObject.NULL))
        }
        val rules = JSONArray()
        pool.rules.forEach { rules.put(it.raw) }
        return JSONObject()
            .put("nodes", nodes)
            .put("groups", groups)
            .put("rules", rules)
            .put("duplicatesRemoved", pool.duplicatesRemoved)
            .put("warnings", JSONArray(pool.warnings))
    }

    private fun decodePool(o: JSONObject): CandidatePool {
        val nodes = ArrayList<ProxyNode>()
        val nArr = o.optJSONArray("nodes") ?: JSONArray()
        for (i in 0 until nArr.length()) {
            val n = nArr.optJSONObject(i) ?: continue
            val headersObj = n.optJSONObject("wsHeaders") ?: JSONObject()
            val headers = headersObj.keys().asSequence().associateWith { headersObj.optString(it) }
            nodes.add(ProxyNode(
                name = n.optString("name"),
                type = n.optString("type"),
                server = n.optString("server"),
                port = n.optInt("port"),
                uuid = n.optString("uuid").takeIf { it.isNotBlank() && it != "null" },
                password = n.optString("password").takeIf { it.isNotBlank() && it != "null" },
                cipher = n.optString("cipher").takeIf { it.isNotBlank() && it != "null" },
                tls = n.optBoolean("tls"),
                servername = n.optString("servername").takeIf { it.isNotBlank() && it != "null" },
                skipCertVerify = n.optBoolean("skipCertVerify"),
                network = n.optString("network").takeIf { it.isNotBlank() && it != "null" },
                wsPath = n.optString("wsPath").takeIf { it.isNotBlank() && it != "null" },
                wsHeaders = headers,
                flow = n.optString("flow").takeIf { it.isNotBlank() && it != "null" },
                realityPublicKey = n.optString("realityPublicKey").takeIf { it.isNotBlank() && it != "null" },
                realityShortId = n.optString("realityShortId").takeIf { it.isNotBlank() && it != "null" },
                clientFingerprint = n.optString("clientFingerprint").takeIf { it.isNotBlank() && it != "null" },
                udp = n.optBoolean("udp"),
            ))
        }
        val groups = ArrayList<ProxyGroup>()
        val gArr = o.optJSONArray("groups") ?: JSONArray()
        for (i in 0 until gArr.length()) {
            val g = gArr.optJSONObject(i) ?: continue
            groups.add(ProxyGroup(
                name = g.optString("name"),
                type = g.optString("type"),
                proxies = toStringList(g.optJSONArray("proxies")),
                use = toStringList(g.optJSONArray("use")),
                url = g.optString("url").takeIf { it.isNotBlank() && it != "null" },
                interval = if (g.isNull("interval")) null else g.optInt("interval"),
                tolerance = if (g.isNull("tolerance")) null else g.optInt("tolerance"),
            ))
        }
        val rules = ArrayList<RoutingRule>()
        val rArr = o.optJSONArray("rules") ?: JSONArray()
        for (i in 0 until rArr.length()) {
            RoutingRule.parse(rArr.optString(i))?.let { rules.add(it) }
        }
        return CandidatePool(
            nodes = nodes,
            groups = groups,
            rules = rules,
            duplicatesRemoved = o.optInt("duplicatesRemoved", 0),
            warnings = toStringList(o.optJSONArray("warnings")),
        )
    }

    private fun encodeNode(n: ProxyNode): JSONObject = JSONObject()
        .put("name", n.name)
        .put("type", n.type)
        .put("server", n.server)
        .put("port", n.port)
        .put("uuid", n.uuid ?: JSONObject.NULL)
        .put("password", n.password ?: JSONObject.NULL)
        .put("cipher", n.cipher ?: JSONObject.NULL)
        .put("tls", n.tls)
        .put("servername", n.servername ?: JSONObject.NULL)
        .put("skipCertVerify", n.skipCertVerify)
        .put("network", n.network ?: JSONObject.NULL)
        .put("wsPath", n.wsPath ?: JSONObject.NULL)
        .put("wsHeaders", JSONObject(n.wsHeaders))
        .put("flow", n.flow ?: JSONObject.NULL)
        .put("realityPublicKey", n.realityPublicKey ?: JSONObject.NULL)
        .put("realityShortId", n.realityShortId ?: JSONObject.NULL)
        .put("clientFingerprint", n.clientFingerprint ?: JSONObject.NULL)
        .put("udp", n.udp)

    private fun toStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() && s != "null" } }
    }
}
