package com.vapk.tv.data

import android.content.Context
import com.vapk.core.config.AppDefaults
import com.vapk.core.config.PreferenceMigrations
import com.vapk.core.config.SharedDns
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyGroup
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.RuleMode
import com.vapk.core.model.SubscriptionConfig
import com.vapk.core.model.UserAgentMode
import com.vapk.core.profile.NetworkProfile
import com.vapk.core.profile.ProfileMeta
import com.vapk.core.profile.ProfileRetention
import com.vapk.core.refresh.SeedSnapshot
import com.vapk.core.rules.DirectDomainRules
import com.vapk.core.subscription.NodeCatalogSnapshot
import com.vapk.core.subscription.NodePoolMaintenance
import com.vapk.tv.net.NetworkProfileResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class AppPreferences(
    val autoStart: Boolean = true,
    val autoConnect: Boolean = true,
    val autoSelect: Boolean = true,
    /** Full refresh/speed-test interval while connected (and stale threshold on reconnect/foreground). */
    val refreshIntervalMinutes: Int = AppDefaults.REFRESH_INTERVAL_MINUTES,
    /** Sustained-probe concurrency (1..3). Quick screening is always fixed at 4-way parallel. */
    val testConcurrency: Int = AppDefaults.TEST_CONCURRENCY,
    val speedTestBytes: Int = AppDefaults.SPEED_TEST_BYTES,
    val latencyTestUrl: String = AppDefaults.LATENCY_TEST_URL,
    // Never use speed.cloudflare.com here: edgetunnel's local speed-test shortcut returns no body.
    // Small 65KB samples overestimate burst bandwidth and selected nodes that stalled video; use a
    // 1MB real file so the score reflects sustained throughput. (gstatic gallery/4.jpg failed on phone.)
    val speedTestUrl: String = AppDefaults.SPEED_TEST_URL,
    // jsDelivr mirror avoids raw.githubusercontent.com timeouts observed on phone networks.
    val gfwlistUrl: String = AppDefaults.GFWLIST_URL,
    // GitHub Releases redirect and raw.githubusercontent.com both timed out on phone tests;
    // jsDelivr serves the same release-branch dlc.dat quickly.
    val geositeUrl: String = AppDefaults.GEOSITE_URL,
    /** User direct domain rules: suffix by default, `full:host` exact match; comma/newline separated. */
    val directDomains: String = "",
    /** DNS resolver for direct domains; must be a reachable IP literal (default AliDNS). */
    val directDnsServer: String = SharedDns.DOMESTIC_SERVER,
    /** Default all-apps-except-bypass; ONLY_SELECTED is an optional advanced mode. */
    val vpnAppMode: VpnAppMode = VpnAppMode.ALL_APPS_EXCEPT_BYPASS,
    /**
     * Package names excluded from the VPN in ALL_APPS_EXCEPT_BYPASS mode (LAN services such as
     * cast receivers, file sharing and local remote-control apps). Their own internet traffic
     * bypasses the proxy as well.
     */
    val vpnBypassPackages: List<String> = VpnBypassRules.RECOMMENDED_PACKAGES,
    /**
     * Package names allowed through the VPN in ONLY_SELECTED mode. Apps not listed here
     * (including their LAN services) connect directly to the underlying network.
     */
    val vpnProxyPackages: List<String> = emptyList(),
    val diagnosticsEnabled: Boolean = false,
    val diagnosticsDeepEnabled: Boolean = false,
    /** Legacy scheduler-only calibration flag; relative Top 8 is now the default behavior. */
    val allowActiveCalibration: Boolean = AppDefaults.ALLOW_ACTIVE_CALIBRATION,
    val relativeTop8Enabled: Boolean = AppDefaults.RELATIVE_TOP8_ENABLED,
    val activeAutoCalibrationEnabled: Boolean = AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED,
)

typealias StoredScore = NodeScoreRecord

object AppRepository {
    private const val PREFS = "vapk_prefs"
    private const val KEY_SUBS = "subscriptions"
    private const val KEY_ACTIVE_SUB = "active_subscription"
    private const val KEY_PREFS = "app_preferences"
    private const val KEY_INSTALL_SALT = "diagnostics_install_salt"
    private const val KEY_POOL_PREFIX = "pool_"
    private const val KEY_SCORES_PREFIX = "scores_"
    private const val KEY_MANUAL_NODE_PREFIX = "manual_node_"
    private const val KEY_AUTO_NODE_PREFIX = "auto_node_"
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

    /** Local-only salt for pseudonymous diagnostics HMAC ids; never exported or written to logs. */
    @Synchronized
    fun installSalt(): String {
        prefs.getString(KEY_INSTALL_SALT, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val salt = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_SALT, salt).apply()
        return salt
    }

    @Synchronized
    fun loadPreferences(): AppPreferences {
        val raw = prefs.getString(KEY_PREFS, null) ?: return AppPreferences()
        return try {
            val o = JSONObject(raw)
            val defaults = AppPreferences()
            val storedSpeedUrl = o.optString("speedTestUrl", defaults.speedTestUrl)
            val storedBytes = o.optInt("speedTestBytes", defaults.speedTestBytes)
            // Migrate old defaults that failed through edgetunnel on real phone tests.
            val (speedUrl, speedBytes) = PreferenceMigrations.normalizeSpeedTest(storedSpeedUrl, storedBytes)
            val storedLatency = o.optString("latencyTestUrl", defaults.latencyTestUrl)
            val latencyUrl = PreferenceMigrations.normalizeLatencyUrl(storedLatency)
            val storedGfw = o.optString("gfwlistUrl", defaults.gfwlistUrl)
            val gfwlistUrl = PreferenceMigrations.normalizeGfwlistUrl(storedGfw)
            val storedGeosite = o.optString("geositeUrl", defaults.geositeUrl)
            val geositeUrl = PreferenceMigrations.normalizeGeositeUrl(storedGeosite)
            var storedInterval = o.optInt("refreshIntervalMinutes", defaults.refreshIntervalMinutes)
            var storedConcurrency = o.optInt("testConcurrency", defaults.testConcurrency)
            var storedAutoStart = o.optBoolean("autoStart", defaults.autoStart)
            val storedAllowActiveCalibration =
                o.optBoolean("allowActiveCalibration", defaults.allowActiveCalibration)
            val storedRelativeTop8Enabled =
                o.optBoolean("relativeTop8Enabled", defaults.relativeTop8Enabled)
            val storedActiveAutoCalibrationEnabled =
                o.optBoolean("activeAutoCalibrationEnabled", defaults.activeAutoCalibrationEnabled)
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
            if (
                !prefs.getBoolean(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, false) ||
                storedAllowActiveCalibration != PreferenceMigrations.DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION ||
                storedRelativeTop8Enabled != PreferenceMigrations.DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED ||
                storedActiveAutoCalibrationEnabled != PreferenceMigrations.DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED
            ) {
                // Direct evolution forces these values; persist the writeback once so the stored
                // JSON matches runtime instead of keeping old grey-release false values.
                prefsMigrated = true
            }
            val result = AppPreferences(
                autoStart = storedAutoStart,
                autoConnect = o.optBoolean("autoConnect", true),
                autoSelect = o.optBoolean("autoSelect", true),
                refreshIntervalMinutes = PreferenceMigrations.clampRefreshInterval(storedInterval),
                testConcurrency = PreferenceMigrations.clampConcurrency(storedConcurrency),
                speedTestBytes = PreferenceMigrations.clampSpeedTestBytes(speedBytes),
                latencyTestUrl = latencyUrl,
                speedTestUrl = speedUrl,
                gfwlistUrl = gfwlistUrl,
                geositeUrl = geositeUrl,
                directDomains = DirectDomainRules.sanitize(o.optString("directDomains", defaults.directDomains)),
                directDnsServer = DirectDomainRules.normalizeDnsServer(
                    o.optString("directDnsServer", defaults.directDnsServer),
                ),
                vpnAppMode = VpnAppMode.fromStored(
                    o.optString("vpnAppMode", defaults.vpnAppMode.storedValue),
                ),
                vpnBypassPackages = loadPackageList(o, "vpnBypassPackages", defaults.vpnBypassPackages),
                vpnProxyPackages = loadPackageList(o, "vpnProxyPackages", defaults.vpnProxyPackages),
                diagnosticsEnabled = o.optBoolean("diagnosticsEnabled", defaults.diagnosticsEnabled),
                diagnosticsDeepEnabled = o.optBoolean("diagnosticsDeepEnabled", defaults.diagnosticsDeepEnabled),
                // Direct evolution: relative Top 8 and active auto-calibration are the only
                // scheduler behavior, so stored false values from older grey-release builds are ignored.
                allowActiveCalibration = PreferenceMigrations.DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION,
                relativeTop8Enabled = PreferenceMigrations.DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED,
                activeAutoCalibrationEnabled = PreferenceMigrations.DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED,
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

    private fun loadPackageList(o: JSONObject, key: String, fallback: List<String>): List<String> {
        if (!o.has(key)) return fallback
        val arr = o.optJSONArray(key)
        if (arr != null) {
            val values = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { values.add(it) }
            }
            return VpnBypassRules.sanitize(values)
        }
        return VpnBypassRules.parseText(o.optString(key, ""))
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
            .put("directDomains", p.directDomains)
            .put("directDnsServer", p.directDnsServer)
            .put("vpnAppMode", p.vpnAppMode.storedValue)
            .put(
                "vpnBypassPackages",
                JSONArray().apply {
                    VpnBypassRules.sanitize(p.vpnBypassPackages).forEach { put(it) }
                },
            )
            .put(
                "vpnProxyPackages",
                JSONArray().apply {
                    VpnBypassRules.sanitize(p.vpnProxyPackages).forEach { put(it) }
                },
            )
            .put("diagnosticsEnabled", p.diagnosticsEnabled)
            .put("diagnosticsDeepEnabled", p.diagnosticsDeepEnabled)
            .put("allowActiveCalibration", p.allowActiveCalibration)
            .put("relativeTop8Enabled", p.relativeTop8Enabled)
            .put("activeAutoCalibrationEnabled", p.activeAutoCalibrationEnabled)
        prefs.edit()
            .putString(KEY_PREFS, o.toString())
            .putBoolean(KEY_REFRESH_INTERVAL_MIGRATED, true)
            .putBoolean(KEY_TEST_CONCURRENCY_MIGRATED, true)
            .putBoolean(KEY_AUTO_START_MIGRATED, true)
            .putBoolean(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, true)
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
        val schedulerStore = schedulerStateStore()
        if (schedulerStore.isSubscriptionTombstoned(config.id)) {
            schedulerStore.bumpSubscriptionEpoch(config.id)
        }
        schedulerStore.clearSubscriptionTombstone(config.id)
        val list = loadSubscriptions().toMutableList()
        val idx = list.indexOfFirst { it.id == config.id }
        if (idx >= 0) list[idx] = config else list.add(config)
        saveSubscriptions(list)
    }

    /** URL/credential changed: drop all derived pools/scores/catalog/scheduler snapshots for this sub. */
    @Synchronized
    fun resetSubscriptionSources(id: String) {
        schedulerStateStore().bumpSubscriptionEpoch(id)
        runCatching { profileDir(id).deleteRecursively() }
        poolFile(id).delete()
        val editor = prefs.edit()
            .remove(KEY_POOL_PREFIX + id)
            .remove(KEY_SCORES_PREFIX + id)
            .remove(KEY_MANUAL_NODE_PREFIX + id)
            .remove(KEY_AUTO_NODE_PREFIX + id)
            .remove(KEY_LAST_UPDATE_PREFIX + id)
            .remove(KEY_LAST_GOOD_PREFIX + id)
            .remove("test_date_$id")
            .remove("test_bytes_$id")
        val scoresPrefix = "$KEY_SCORES_PREFIX${id}_"
        val lastUpdatePrefix = "$KEY_LAST_UPDATE_PREFIX${id}_"
        prefs.all.keys.forEach { key ->
            if (key.startsWith(scoresPrefix) && NetworkProfile.isValidId(key.removePrefix(scoresPrefix))) {
                editor.remove(key)
            } else if (key.startsWith(lastUpdatePrefix) && NetworkProfile.isValidId(key.removePrefix(lastUpdatePrefix))) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    @Synchronized
    fun deleteSubscription(id: String) {
        val schedulerStore = schedulerStateStore()
        schedulerStore.bumpSubscriptionEpoch(id)
        schedulerStore.tombstoneSubscription(id)
        saveSubscriptions(loadSubscriptions().filterNot { it.id == id })
        val editor = prefs.edit()
            .remove(KEY_POOL_PREFIX + id)
            .remove(KEY_SCORES_PREFIX + id)
            .remove(KEY_MANUAL_NODE_PREFIX + id)
            .remove(KEY_AUTO_NODE_PREFIX + id)
            .remove(KEY_LAST_UPDATE_PREFIX + id)
            .remove(KEY_LAST_GOOD_PREFIX + id)
            .remove("test_date_$id")
            .remove("test_bytes_$id")
        // Remove only exact per-profile keys for this subscription (suffix must be a valid
        // 16-hex profile id); never use a broad prefix match that could hit other subscriptions.
        val scoresPrefix = "$KEY_SCORES_PREFIX${id}_"
        val lastUpdatePrefix = "$KEY_LAST_UPDATE_PREFIX${id}_"
        prefs.all.keys.forEach { key ->
            if (key.startsWith(scoresPrefix) && NetworkProfile.isValidId(key.removePrefix(scoresPrefix))) {
                editor.remove(key)
            } else if (key.startsWith(lastUpdatePrefix) && NetworkProfile.isValidId(key.removePrefix(lastUpdatePrefix))) {
                editor.remove(key)
            }
        }
        editor.apply()
        runCatching { profileDir(id).deleteRecursively() }
        poolFile(id).delete()
        if (getActiveSubscriptionId() == id) setActiveSubscriptionId(loadSubscriptions().firstOrNull { it.enabled }?.id ?: loadSubscriptions().firstOrNull()?.id)
    }

    @Synchronized
    fun loadSubscriptionById(id: String): SubscriptionConfig? = loadSubscriptions().firstOrNull { it.id == id }

    @Synchronized
    fun getActiveSubscriptionId(): String? = prefs.getString(KEY_ACTIVE_SUB, null)

    @Synchronized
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

    private fun profilesRoot(): File = File(appContext.filesDir, "profiles")

    private fun profileDir(subscriptionId: String): File = File(profilesRoot(), subscriptionId)

    /** Shared atomic JSON store for incremental scheduler snapshots (per subscription/profile). */
    fun schedulerStateStore(): com.vapk.core.scheduler.SchedulerStateStore =
        com.vapk.core.scheduler.FileSchedulerStateStore(profilesDir = { profileDir(it) })

    private fun profilePoolFile(subscriptionId: String, profileId: String): File =
        File(profileDir(subscriptionId), "pool_$profileId.json")

    private fun catalogFile(subscriptionId: String): File =
        File(profileDir(subscriptionId), "catalog.json")

    private fun poolFile(subscriptionId: String): File = File(appContext.filesDir, "pool_$subscriptionId.json")

    private fun normalizedProfileId(profileId: String): String =
        if (NetworkProfile.isValidId(profileId)) profileId else NetworkProfile.DEFAULT_PROFILE_ID

    private fun profileScoresKey(subscriptionId: String, profileId: String): String =
        "$KEY_SCORES_PREFIX${subscriptionId}_$profileId"

    private fun profileLastUpdateKey(subscriptionId: String, profileId: String): String =
        "$KEY_LAST_UPDATE_PREFIX${subscriptionId}_$profileId"

    private fun writeTextAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    fun currentProfileId(): String = NetworkProfileResolver.currentProfileId(appContext)

    @Synchronized
    fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool? {
        val id = normalizedProfileId(profileId)
        val file = profilePoolFile(subscriptionId, id)
        if (!file.isFile) return null
        val raw = runCatching { file.readText() }.getOrNull() ?: return null
        return runCatching {
            val o = JSONObject(raw)
            if (o.optInt("version", 1) > 1) return null
            decodePool(o)
        }.getOrNull()
    }

    @Synchronized
    fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        val id = normalizedProfileId(profileId)
        val text = encodePool(pool).put("version", 1).toString()
        writeTextAtomic(profilePoolFile(subscriptionId, id), text)
        // Protect both the just-written profile and the actual current profile (if resolvable),
        // so a network/profile race can never evict the active profile.
        val current = runCatching { currentProfileId() }.getOrDefault(id)
        pruneProfiles(subscriptionId, current, extraProtected = setOf(id))
    }

    @Synchronized
    fun loadProfileScores(subscriptionId: String, profileId: String): List<StoredScore> {
        val id = normalizedProfileId(profileId)
        return decodeScores(prefs.getString(profileScoresKey(subscriptionId, id), null))
    }

    @Synchronized
    fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<StoredScore>) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        val id = normalizedProfileId(profileId)
        prefs.edit().putString(profileScoresKey(subscriptionId, id), encodeScores(scores)).apply()
    }

    @Synchronized
    fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long? {
        val id = normalizedProfileId(profileId)
        return prefs.getLong(profileLastUpdateKey(subscriptionId, id), 0L).takeIf { it > 0L }
    }

    @Synchronized
    fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        val id = normalizedProfileId(profileId)
        val editor = prefs.edit()
        if (timestamp == null) editor.remove(profileLastUpdateKey(subscriptionId, id))
        else editor.putLong(profileLastUpdateKey(subscriptionId, id), timestamp)
        editor.apply()
    }

    @Synchronized
    fun clearProfile(subscriptionId: String, profileId: String) {
        val id = normalizedProfileId(profileId)
        profilePoolFile(subscriptionId, id).delete()
        File(profileDir(subscriptionId), "scheduler_$id.json").delete()
        prefs.edit()
            .remove(profileScoresKey(subscriptionId, id))
            .remove(profileLastUpdateKey(subscriptionId, id))
            .apply()
    }

    /** Legacy pool snapshot (read-only fallback; never written by the profile engine). */
    private fun loadLegacyPool(subscriptionId: String): CandidatePool? {
        val file = poolFile(subscriptionId)
        val raw = when {
            file.exists() -> runCatching { file.readText() }.getOrNull()
            else -> prefs.getString(KEY_POOL_PREFIX + subscriptionId, null)
        } ?: return null
        return runCatching { decodePool(JSONObject(raw)) }.getOrNull()
    }

    private fun loadLegacyScores(subscriptionId: String): List<StoredScore> =
        decodeScores(prefs.getString(KEY_SCORES_PREFIX + subscriptionId, null))

    private fun loadLegacyLastUpdate(subscriptionId: String): Long =
        prefs.getLong(KEY_LAST_UPDATE_PREFIX + subscriptionId, 0L).takeIf { it > 0L } ?: 0L

    /**
     * Picks the most recently updated valid pool from other network profiles (or the legacy
     * snapshot) to seed a brand-new profile. Empty/corrupt pools are skipped.
     */
    @Synchronized
    fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? {
        val exclude = normalizedProfileId(excludeProfileId)
        data class Candidate(val timestamp: Long, val orderKey: String, val seed: SeedSnapshot)

        val candidates = ArrayList<Candidate>()
        val dir = profileDir(subscriptionId)
        dir.listFiles().orEmpty().forEach { file ->
            val name = file.name
            if (!name.startsWith("pool_") || !name.endsWith(".json")) return@forEach
            val pid = name.removePrefix("pool_").removeSuffix(".json")
            if (!NetworkProfile.isValidId(pid) || pid == exclude) return@forEach
            val pool = loadProfilePool(subscriptionId, pid) ?: return@forEach
            if (pool.nodes.isEmpty()) return@forEach
            val ts = getProfileLastUpdate(subscriptionId, pid) ?: 0L
            candidates.add(
                Candidate(
                    timestamp = ts,
                    orderKey = pid,
                    seed = SeedSnapshot(
                        pool = pool,
                        scores = loadProfileScores(subscriptionId, pid),
                        sourceProfileId = pid,
                        sourceType = "other_profile",
                        lastUpdatedAt = ts.takeIf { it > 0L },
                    ),
                ),
            )
        }
        loadLegacyPool(subscriptionId)?.takeIf { it.nodes.isNotEmpty() }?.let { pool ->
            val ts = loadLegacyLastUpdate(subscriptionId)
            candidates.add(
                Candidate(
                    timestamp = ts,
                    orderKey = "legacy",
                    seed = SeedSnapshot(
                        pool = pool,
                        scores = loadLegacyScores(subscriptionId),
                        sourceProfileId = null,
                        sourceType = "legacy",
                        lastUpdatedAt = ts.takeIf { it > 0L },
                    ),
                ),
            )
        }
        return candidates
            .sortedWith(compareByDescending<Candidate> { it.timestamp }.thenBy { it.orderKey })
            .firstOrNull()
            ?.seed
    }

    @Synchronized
    fun loadNodeCatalog(subscriptionId: String): NodeCatalogSnapshot {
        val file = catalogFile(subscriptionId)
        if (!file.isFile) return NodeCatalogSnapshot()
        return runCatching {
            val o = JSONObject(file.readText())
            if (o.optInt("version", 1) > 1) return NodeCatalogSnapshot()
            val pool = decodePool(o)
            NodeCatalogSnapshot(nodes = pool.nodes, groups = pool.groups, rules = pool.rules)
        }.getOrDefault(NodeCatalogSnapshot())
    }

    @Synchronized
    fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        val text = encodePool(snapshot.toCandidatePool()).put("version", 1).toString()
        writeTextAtomic(catalogFile(subscriptionId), text)
    }

    /** Drops oldest profiles beyond [NetworkProfile.MAX_PROFILES], always keeping current. */
    @Synchronized
    fun pruneProfiles(
        subscriptionId: String,
        currentProfileId: String = currentProfileId(),
        extraProtected: Set<String> = emptySet(),
    ) {
        val dir = profileDir(subscriptionId)
        if (!dir.isDirectory) return
        val profiles = dir.listFiles().orEmpty().mapNotNull { file ->
            val name = file.name
            if (!name.startsWith("pool_") || !name.endsWith(".json")) return@mapNotNull null
            val pid = name.removePrefix("pool_").removeSuffix(".json")
            if (!NetworkProfile.isValidId(pid)) return@mapNotNull null
            ProfileMeta(profileId = pid, lastUpdatedAt = getProfileLastUpdate(subscriptionId, pid))
        }
        val protected = extraProtected.map(::normalizedProfileId).toSet()
        val expired = ProfileRetention.selectExpired(
            profiles,
            normalizedProfileId(currentProfileId),
            NetworkProfile.MAX_PROFILES,
            protected,
        )
        if (expired.isEmpty()) return
        val editor = prefs.edit()
        expired.forEach { pid ->
            File(dir, "pool_$pid.json").delete()
            File(dir, "scheduler_$pid.json").delete()
            editor.remove(profileScoresKey(subscriptionId, pid))
            editor.remove(profileLastUpdateKey(subscriptionId, pid))
        }
        editor.apply()
    }

    /** Current-profile pool, falling back to a seed only when the profile has no own snapshot. */
    @Synchronized
    fun loadEffectivePool(subscriptionId: String): CandidatePool? {
        val profileId = currentProfileId()
        return loadProfilePool(subscriptionId, profileId) ?: loadSeedSnapshot(subscriptionId, profileId)?.pool
    }

    @Synchronized
    fun loadPool(subscriptionId: String): CandidatePool? = loadEffectivePool(subscriptionId)

    @Synchronized
    fun savePool(subscriptionId: String, pool: CandidatePool) {
        saveProfilePool(subscriptionId, currentProfileId(), pool)
    }

    /**
     * Removes nodes that failed a live health check from the specified profile's persisted pool
     * and marks their scores ineligible. The catalog and other profiles are untouched.
     */
    @Synchronized
    fun demoteNodes(
        subscriptionId: String,
        profileId: String,
        failedKeys: Set<String>,
        reason: String = NodePoolMaintenance.DEFAULT_FAILURE_REASON,
    ) {
        if (failedKeys.isEmpty()) return
        val id = normalizedProfileId(profileId)
        val scores = loadProfileScores(subscriptionId, id)
        val pool = loadProfilePool(subscriptionId, id) ?: return
        val result = NodePoolMaintenance.demoteNodes(pool, scores, failedKeys, System.currentTimeMillis(), reason)
        if (result.scores.isNotEmpty()) saveProfileScores(subscriptionId, id, result.scores)
        val updatedPool = result.pool
        if (updatedPool != null && updatedPool.nodes.size != pool.nodes.size) {
            saveProfilePool(subscriptionId, id, updatedPool)
        }
    }

    @Synchronized
    fun demoteNodes(subscriptionId: String, failedKeys: Set<String>, reason: String = NodePoolMaintenance.DEFAULT_FAILURE_REASON) =
        demoteNodes(subscriptionId, currentProfileId(), failedKeys, reason)

    private fun decodeScores(raw: String?): List<StoredScore> {
        if (raw == null) return emptyList()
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

    private fun encodeScores(scores: List<StoredScore>): String {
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
        return arr.toString()
    }

    @Synchronized
    fun loadScores(subscriptionId: String): List<StoredScore> =
        loadProfileScores(subscriptionId, currentProfileId())

    @Synchronized
    fun saveScores(subscriptionId: String, scores: List<StoredScore>) {
        saveProfileScores(subscriptionId, currentProfileId(), scores)
    }

    @Synchronized
    fun getManualNodeKey(subscriptionId: String): String? {
        migrateLegacyManualIfAuto(subscriptionId)
        return prefs.getString(KEY_MANUAL_NODE_PREFIX + subscriptionId, null)
    }

    fun getAutoSelectedNodeKey(subscriptionId: String): String? {
        migrateLegacyManualIfAuto(subscriptionId)
        return prefs.getString(KEY_AUTO_NODE_PREFIX + subscriptionId, null)
    }

    fun setAutoSelectedNodeKey(subscriptionId: String, key: String?) {
        val editor = prefs.edit()
        if (key == null) editor.remove(KEY_AUTO_NODE_PREFIX + subscriptionId)
        else editor.putString(KEY_AUTO_NODE_PREFIX + subscriptionId, key)
        editor.apply()
    }

    /** Legacy single manual_node_* was written by auto mode; split it on first access. */
    private fun migrateLegacyManualIfAuto(subscriptionId: String) {
        val manualKey = KEY_MANUAL_NODE_PREFIX + subscriptionId
        val legacy = prefs.getString(manualKey, null) ?: return
        if (!loadPreferences().autoSelect) return
        prefs.edit()
            .putString(KEY_AUTO_NODE_PREFIX + subscriptionId, legacy)
            .remove(manualKey)
            .apply()
    }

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
        setProfileLastUpdate(subscriptionId, currentProfileId(), timestamp)
    }

    @Synchronized
    fun getLastUpdate(subscriptionId: String): Long? =
        getProfileLastUpdate(subscriptionId, currentProfileId())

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
