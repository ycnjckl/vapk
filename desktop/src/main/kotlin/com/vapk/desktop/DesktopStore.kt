package com.vapk.desktop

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
import com.vapk.core.scheduler.DiagnosticsPrivacy
import com.vapk.core.subscription.NodePoolMaintenance
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.UUID

data class DesktopPrefs(
    val socksPort: Int = 12808,
    val httpPort: Int = 12809,
    val autoConnect: Boolean = true,
    val autoSelect: Boolean = true,
    val minimizeToTray: Boolean = true,
    val refreshIntervalMinutes: Int = AppDefaults.REFRESH_INTERVAL_MINUTES,
    /** Sustained-probe concurrency (1..3); quick screening is fixed at 4-way parallel. */
    val testConcurrency: Int = AppDefaults.TEST_CONCURRENCY,
    val speedTestBytes: Int = AppDefaults.SPEED_TEST_BYTES,
    val latencyTestUrl: String = AppDefaults.LATENCY_TEST_URL,
    val speedTestUrl: String = AppDefaults.SPEED_TEST_URL,
    val gfwlistUrl: String = AppDefaults.GFWLIST_URL,
    val geositeUrl: String = AppDefaults.GEOSITE_URL,
    val geoipUrl: String = AppDefaults.GEOIP_URL,
    val directDomains: String = "",
    val directDnsServer: String = SharedDns.DOMESTIC_SERVER,
    val diagnosticsEnabled: Boolean = false,
    val diagnosticsDeepEnabled: Boolean = false,
    val allowActiveCalibration: Boolean = AppDefaults.ALLOW_ACTIVE_CALIBRATION,
    val relativeTop8Enabled: Boolean = AppDefaults.RELATIVE_TOP8_ENABLED,
    val activeAutoCalibrationEnabled: Boolean = AppDefaults.ACTIVE_AUTO_CALIBRATION_ENABLED,
)

data class WindowBounds(
    val x: Int?,
    val y: Int?,
    val width: Int,
    val height: Int,
    val maximized: Boolean,
)

/** Desktop-local persistence: settings/subscriptions in properties files, pool/scores in compact binary. */
object DesktopStore {
    const val APP_VERSION = "2.0.8"

    private const val MIN_WINDOW_WIDTH = 640
    private const val MIN_WINDOW_HEIGHT = 480
    private const val MAX_WINDOW_DIMENSION = 100_000

    private lateinit var dataDir: File
    private lateinit var prefsFile: File
    private lateinit var subsFile: File
    private lateinit var stateFile: File

    fun init(customDataDir: File? = null) {
        val override = customDataDir
            ?: System.getProperty("vapk.dataDir")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: System.getenv("VAPK_DESKTOP_DATA")?.takeIf { it.isNotBlank() }?.let(::File)
        dataDir = override ?: run {
            val appData = System.getenv("APPDATA")
            if (!appData.isNullOrBlank()) File(appData, "Vapk") else File(System.getProperty("user.home"), ".vapk")
        }
        dataDir.mkdirs()
        prefsFile = File(dataDir, "settings.properties")
        subsFile = File(dataDir, "subscriptions.properties")
        stateFile = File(dataDir, "state.properties")
        ensureAssets()
        if (loadPrefs().diagnosticsEnabled) {
            runCatching { DiagnosticsPrivacy.configureInstallSalt(installSalt()) }
        }
    }

    fun dataDir(): File = dataDir

    /** Last persisted main-window placement; null when missing or invalid. */
    @Synchronized
    fun loadWindowBounds(): WindowBounds? {
        val st = loadProps(stateFile)
        val width = st.getProperty("windowWidth")?.toIntOrNull() ?: return null
        val height = st.getProperty("windowHeight")?.toIntOrNull() ?: return null
        if (width < MIN_WINDOW_WIDTH || height < MIN_WINDOW_HEIGHT) return null
        if (width > MAX_WINDOW_DIMENSION || height > MAX_WINDOW_DIMENSION) return null
        val x = st.getProperty("windowX")?.toIntOrNull()
        val y = st.getProperty("windowY")?.toIntOrNull()
        val maximized = st.getProperty("windowMaximized")?.toBooleanStrictOrNull() ?: false
        return WindowBounds(x = x, y = y, width = width, height = height, maximized = maximized)
    }

    /** Persist main-window placement into state.properties without touching other keys. */
    @Synchronized
    fun saveWindowBounds(x: Int?, y: Int?, width: Int, height: Int, maximized: Boolean) {
        val safeWidth = width.coerceIn(MIN_WINDOW_WIDTH, MAX_WINDOW_DIMENSION)
        val safeHeight = height.coerceIn(MIN_WINDOW_HEIGHT, MAX_WINDOW_DIMENSION)
        val st = loadProps(stateFile)
        if (x != null) st.setProperty("windowX", x.toString()) else st.remove("windowX")
        if (y != null) st.setProperty("windowY", y.toString()) else st.remove("windowY")
        st.setProperty("windowWidth", safeWidth.toString())
        st.setProperty("windowHeight", safeHeight.toString())
        st.setProperty("windowMaximized", maximized.toString())
        saveProps(stateFile, st)
    }

    /** Local-only salt for pseudonymous diagnostics HMAC ids; never exported or written to logs. */
    @Synchronized
    fun installSalt(): String {
        val st = loadProps(stateFile)
        st.getProperty("diagnosticsInstallSalt")?.takeIf { it.isNotBlank() }?.let { return it }
        val salt = java.util.UUID.randomUUID().toString()
        st.setProperty("diagnosticsInstallSalt", salt)
        saveProps(stateFile, st)
        return salt
    }

    fun runtimeDir(): File {
        val override = System.getProperty("vapk.runtimeDir")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: System.getenv("VAPK_DESKTOP_RUNTIME")?.takeIf { it.isNotBlank() }?.let(::File)
        if (override != null) return override
        val codeSource = runCatching {
            File(DesktopStore::class.java.protectionDomain.codeSource.location.toURI())
        }.getOrNull()
        val nearJar = codeSource?.parentFile?.resolve("runtime")
        if (nearJar != null && nearJar.isDirectory) return nearJar
        return File("runtime").absoluteFile
    }

    fun assetDir(): File = dataDir

    fun xrayBin(): File {
        val override = System.getenv("VAPK_XRAY_BIN")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("vapk.xrayBin")?.takeIf { it.isNotBlank() }
        if (override != null) return File(override)
        val isWindows = System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")
        return File(runtimeDir(), if (isWindows) "xray.exe" else "xray")
    }

    fun ensureAssets() {
        val runtime = runtimeDir()
        for (name in listOf("geosite.dat", "geoip.dat", "gfwlist.txt")) {
            val target = File(dataDir, name)
            val source = File(runtime, name)
            if (!target.exists() && source.isFile) {
                runCatching { source.copyTo(target, overwrite = false) }
            }
        }
    }

    private fun loadProps(file: File): Properties {
        val p = Properties()
        if (file.isFile) runCatching { FileInputStream(file).use { p.load(it) } }
        return p
    }

    private fun replaceFile(tmp: File, target: File) {
        try {
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }.onFailure {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun saveProps(file: File, p: Properties) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { p.store(it, "Vapk desktop") }
        replaceFile(tmp, file)
    }

    @Synchronized
    fun loadPrefs(): DesktopPrefs {
        val p = loadProps(prefsFile)
        val d = DesktopPrefs()
        val latencyUrl = PreferenceMigrations.normalizeLatencyUrl(p.getProperty("latencyTestUrl"))
        val (speedUrl, speedBytes) = PreferenceMigrations.normalizeSpeedTest(
            p.getProperty("speedTestUrl"),
            p.getProperty("speedTestBytes")?.toIntOrNull(),
        )
        var storedInterval = PreferenceMigrations.clampRefreshInterval(
            p.getProperty("refreshIntervalMinutes")?.toIntOrNull() ?: d.refreshIntervalMinutes,
        )
        var prefsDirty = false
        if (p.getProperty("refreshIntervalV2Migrated") != "true") {
            // Old default was 120 minutes; migrate once to the hourly schedule.
            if (storedInterval == 120) storedInterval = d.refreshIntervalMinutes
            p.setProperty("refreshIntervalMinutes", storedInterval.toString())
            p.setProperty("refreshIntervalV2Migrated", "true")
            prefsDirty = true
        }
        val directEvolutionForced = listOf(
            "allowActiveCalibration" to PreferenceMigrations.DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION,
            "relativeTop8Enabled" to PreferenceMigrations.DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED,
            "activeAutoCalibrationEnabled" to PreferenceMigrations.DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED,
        )
        val directEvolutionNeedsWrite =
            p.getProperty(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY) != "true" ||
                directEvolutionForced.any { (key, value) -> p.getProperty(key) != value.toString() }
        if (directEvolutionNeedsWrite) {
            // Direct evolution: persist the forced defaults so settings.properties matches runtime
            // and older false values are not re-read on next launch.
            for ((key, value) in directEvolutionForced) p.setProperty(key, value.toString())
            p.setProperty(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, "true")
            prefsDirty = true
        }
        if (prefsDirty) saveProps(prefsFile, p)
        return DesktopPrefs(
            socksPort = p.getProperty("socksPort")?.toIntOrNull()?.coerceIn(1024, 65535) ?: d.socksPort,
            httpPort = p.getProperty("httpPort")?.toIntOrNull()?.coerceIn(1024, 65535) ?: d.httpPort,
            autoConnect = p.getProperty("autoConnect")?.toBooleanStrictOrNull() ?: d.autoConnect,
            autoSelect = p.getProperty("autoSelect")?.toBooleanStrictOrNull() ?: d.autoSelect,
            minimizeToTray = p.getProperty("minimizeToTray")?.toBooleanStrictOrNull() ?: d.minimizeToTray,
            refreshIntervalMinutes = storedInterval,
            testConcurrency = PreferenceMigrations.clampConcurrency(
                p.getProperty("testConcurrency")?.toIntOrNull() ?: d.testConcurrency,
            ),
            speedTestBytes = PreferenceMigrations.clampSpeedTestBytes(speedBytes),
            latencyTestUrl = latencyUrl,
            speedTestUrl = speedUrl,
            gfwlistUrl = PreferenceMigrations.normalizeGfwlistUrl(p.getProperty("gfwlistUrl")),
            geositeUrl = PreferenceMigrations.normalizeGeositeUrl(p.getProperty("geositeUrl")),
            geoipUrl = p.getProperty("geoipUrl")?.takeIf { it.isNotBlank() } ?: d.geoipUrl,
            directDomains = DirectDomainRules.sanitize(p.getProperty("directDomains").orEmpty()),
            directDnsServer = DirectDomainRules.normalizeDnsServer(p.getProperty("directDnsServer")),
            diagnosticsEnabled = p.getProperty("diagnosticsEnabled")?.toBooleanStrictOrNull() ?: d.diagnosticsEnabled,
            diagnosticsDeepEnabled = p.getProperty("diagnosticsDeepEnabled")?.toBooleanStrictOrNull() ?: d.diagnosticsDeepEnabled,
            // Direct evolution: relative Top 8 and active auto-calibration are always on, even
            // for existing installs that stored the old grey-release false values.
            allowActiveCalibration = PreferenceMigrations.DIRECT_EVOLUTION_ALLOW_ACTIVE_CALIBRATION,
            relativeTop8Enabled = PreferenceMigrations.DIRECT_EVOLUTION_RELATIVE_TOP8_ENABLED,
            activeAutoCalibrationEnabled = PreferenceMigrations.DIRECT_EVOLUTION_ACTIVE_AUTO_CALIBRATION_ENABLED,
        )
    }

    @Synchronized
    fun savePrefs(p: DesktopPrefs) {
        val o = Properties()
        o.setProperty("socksPort", p.socksPort.toString())
        o.setProperty("httpPort", p.httpPort.toString())
        o.setProperty("autoConnect", p.autoConnect.toString())
        o.setProperty("autoSelect", p.autoSelect.toString())
        o.setProperty("minimizeToTray", p.minimizeToTray.toString())
        o.setProperty("refreshIntervalMinutes", p.refreshIntervalMinutes.toString())
        o.setProperty("refreshIntervalV2Migrated", "true")
        o.setProperty("testConcurrency", p.testConcurrency.toString())
        o.setProperty("speedTestBytes", p.speedTestBytes.toString())
        o.setProperty("latencyTestUrl", p.latencyTestUrl)
        o.setProperty("speedTestUrl", p.speedTestUrl)
        o.setProperty("gfwlistUrl", p.gfwlistUrl)
        o.setProperty("geositeUrl", p.geositeUrl)
        o.setProperty("geoipUrl", p.geoipUrl)
        o.setProperty("directDomains", p.directDomains)
        o.setProperty("directDnsServer", p.directDnsServer)
        o.setProperty("diagnosticsEnabled", p.diagnosticsEnabled.toString())
        o.setProperty("diagnosticsDeepEnabled", p.diagnosticsDeepEnabled.toString())
        o.setProperty("allowActiveCalibration", p.allowActiveCalibration.toString())
        o.setProperty("relativeTop8Enabled", p.relativeTop8Enabled.toString())
        o.setProperty("activeAutoCalibrationEnabled", p.activeAutoCalibrationEnabled.toString())
        o.setProperty(PreferenceMigrations.DIRECT_EVOLUTION_MIGRATED_KEY, "true")
        saveProps(prefsFile, o)
    }

    @Synchronized
    fun loadSubscriptions(): List<SubscriptionConfig> {
        val p = loadProps(subsFile)
        val count = p.getProperty("count")?.toIntOrNull() ?: 0
        val list = (0 until count).mapNotNull { i ->
            val prefix = "s$i."
            val id = p.getProperty(prefix + "id") ?: return@mapNotNull null
            val url = p.getProperty(prefix + "url") ?: return@mapNotNull null
            SubscriptionConfig(
                id = id,
                name = p.getProperty(prefix + "name") ?: "订阅",
                url = url,
                enabled = p.getProperty(prefix + "enabled")?.toBooleanStrictOrNull() ?: true,
                refreshCount = p.getProperty(prefix + "refreshCount")?.toIntOrNull()?.coerceIn(1, 10) ?: 1,
                updateIntervalHours = p.getProperty(prefix + "updateIntervalHours")?.toIntOrNull()?.coerceIn(1, 168) ?: 12,
                ruleMode = runCatching { RuleMode.valueOf(p.getProperty(prefix + "ruleMode") ?: RuleMode.GFWLIST_GEOSITE.name) }
                    .getOrDefault(RuleMode.GFWLIST_GEOSITE),
                preserveProviderRules = p.getProperty(prefix + "preserveProviderRules")?.toBooleanStrictOrNull() ?: true,
                quotaLimited = p.getProperty(prefix + "quotaLimited")?.toBooleanStrictOrNull() ?: false,
                dailyTestBudgetMb = p.getProperty(prefix + "dailyTestBudgetMb")?.toIntOrNull()?.coerceIn(1, 2000) ?: 100,
                userAgentMode = UserAgentMode.AUTO,
                downloadViaProxy = false,
                lastUpdatedAt = p.getProperty(prefix + "lastUpdatedAt")?.toLongOrNull(),
            )
        }
        if (p.getProperty("poolV2Migrated") != "true") {
            val migrated = list.map { if (it.refreshCount == 3) it.copy(refreshCount = 1) else it }
            saveSubscriptions(migrated)
            return migrated
        }
        return list
    }

    @Synchronized
    fun saveSubscriptions(list: List<SubscriptionConfig>) {
        val p = Properties()
        p.setProperty("count", list.size.toString())
        p.setProperty("poolV2Migrated", "true")
        list.forEachIndexed { i, s ->
            val prefix = "s$i."
            p.setProperty(prefix + "id", s.id)
            p.setProperty(prefix + "name", s.name)
            p.setProperty(prefix + "url", s.url)
            p.setProperty(prefix + "enabled", s.enabled.toString())
            p.setProperty(prefix + "refreshCount", s.refreshCount.toString())
            p.setProperty(prefix + "updateIntervalHours", s.updateIntervalHours.toString())
            p.setProperty(prefix + "ruleMode", s.ruleMode.name)
            p.setProperty(prefix + "preserveProviderRules", s.preserveProviderRules.toString())
            p.setProperty(prefix + "quotaLimited", s.quotaLimited.toString())
            p.setProperty(prefix + "dailyTestBudgetMb", s.dailyTestBudgetMb.toString())
            s.lastUpdatedAt?.let { p.setProperty(prefix + "lastUpdatedAt", it.toString()) }
        }
        saveProps(subsFile, p)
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
        File(dataDir, "pool_$id.bin").delete()
        File(dataDir, "scores_$id.bin").delete()
        val st = loadProps(stateFile)
        val lastUpdatePrefix = "lastUpdate_${id}_"
        st.keys().toList().forEach { key ->
            val k = key.toString()
            when {
                k == "manual_$id" -> st.remove(key)
                k == "autoSelected_$id" -> st.remove(key)
                k == "lastGood_$id" -> st.remove(key)
                k == "testDate_$id" -> st.remove(key)
                k == "testBytes_$id" -> st.remove(key)
                k == "lastUpdate_$id" -> st.remove(key)
                k.startsWith(lastUpdatePrefix) &&
                    NetworkProfile.isValidId(k.removePrefix(lastUpdatePrefix)) -> st.remove(key)
            }
        }
        saveProps(stateFile, st)
    }

    @Synchronized
    fun deleteSubscription(id: String) {
        val schedulerStore = schedulerStateStore()
        schedulerStore.bumpSubscriptionEpoch(id)
        schedulerStore.tombstoneSubscription(id)
        val wasActive = getActiveSubscriptionId() == id
        saveSubscriptions(loadSubscriptions().filterNot { it.id == id })
        val st = loadProps(stateFile)
        if (wasActive) st.remove("activeSubscription")
        val lastUpdatePrefix = "lastUpdate_${id}_"
        st.keys().toList().forEach { key ->
            val k = key.toString()
            when {
                k == "manual_$id" -> st.remove(key)
                k == "autoSelected_$id" -> st.remove(key)
                k == "lastGood_$id" -> st.remove(key)
                k == "testDate_$id" -> st.remove(key)
                k == "testBytes_$id" -> st.remove(key)
                k == "lastUpdate_$id" -> st.remove(key)
                k.startsWith(lastUpdatePrefix) &&
                    NetworkProfile.isValidId(k.removePrefix(lastUpdatePrefix)) -> st.remove(key)
            }
        }
        saveProps(stateFile, st)
        runCatching { profileDir(id).deleteRecursively() }
        File(dataDir, "pool_$id.bin").delete()
        File(dataDir, "scores_$id.bin").delete()
    }

    @Synchronized
    fun getActiveSubscriptionId(): String? = loadProps(stateFile).getProperty("activeSubscription")

    @Synchronized
    fun setActiveSubscriptionId(id: String?) {
        val st = loadProps(stateFile)
        if (id == null) st.remove("activeSubscription") else st.setProperty("activeSubscription", id)
        saveProps(stateFile, st)
    }

    @Synchronized
    fun activeSubscription(): SubscriptionConfig? {
        val list = loadSubscriptions().filter { it.enabled }
        if (list.isEmpty()) return null
        val id = getActiveSubscriptionId()
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    @Synchronized
    private fun stateGet(key: String): String? = loadProps(stateFile).getProperty(key)

    @Synchronized
    private fun stateSet(key: String, value: String?) {
        val st = loadProps(stateFile)
        if (value == null) st.remove(key) else st.setProperty(key, value)
        saveProps(stateFile, st)
    }

    @Synchronized
    fun getManualNodeKey(subId: String): String? {
        migrateLegacyManualIfAuto(subId)
        return stateGet("manual_$subId")
    }

    @Synchronized
    fun setManualNodeKey(subId: String, key: String?) = stateSet("manual_$subId", key)

    @Synchronized
    fun getAutoSelectedNodeKey(subId: String): String? {
        migrateLegacyManualIfAuto(subId)
        return stateGet("autoSelected_$subId")
    }

    @Synchronized
    fun setAutoSelectedNodeKey(subId: String, key: String?) = stateSet("autoSelected_$subId", key)

    private fun migrateLegacyManualIfAuto(subId: String) {
        val st = loadProps(stateFile)
        val manual = st.getProperty("manual_$subId") ?: return
        if (!loadPrefs().autoSelect) return
        st.remove("manual_$subId")
        st.setProperty("autoSelected_$subId", manual)
        saveProps(stateFile, st)
    }
    @Synchronized
    fun getLastGoodNodeKey(subId: String): String? = stateGet("lastGood_$subId")
    @Synchronized
    fun setLastGoodNodeKey(subId: String, key: String?) = stateSet("lastGood_$subId", key)
    @Synchronized
    fun getLastUpdate(subId: String): Long? = getProfileLastUpdate(subId, currentProfileId())
    @Synchronized
    fun setLastUpdate(subId: String, ts: Long) = setProfileLastUpdate(subId, currentProfileId(), ts)
    @Synchronized
    fun getRuleUpdatedAt(): Long = stateGet("ruleUpdatedAt")?.toLongOrNull() ?: 0L
    @Synchronized
    fun setRuleUpdatedAt(ts: Long) = stateSet("ruleUpdatedAt", ts.toString())

    /** Remove nodes that failed a live health check from one explicit profile. */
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
    fun demoteNodes(
        subscriptionId: String,
        failedKeys: Set<String>,
        reason: String = NodePoolMaintenance.DEFAULT_FAILURE_REASON,
    ) = demoteNodes(subscriptionId, currentProfileId(), failedKeys, reason)

    private fun todayKey(): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    @Synchronized
    fun getTestBytesUsedToday(subId: String): Long {
        val st = loadProps(stateFile)
        if (st.getProperty("testDate_$subId") != todayKey()) return 0L
        return st.getProperty("testBytes_$subId")?.toLongOrNull() ?: 0L
    }

    @Synchronized
    fun addTestBytesUsedToday(subId: String, bytes: Long) {
        val st = loadProps(stateFile)
        val today = todayKey()
        val used = if (st.getProperty("testDate_$subId") == today) {
            st.getProperty("testBytes_$subId")?.toLongOrNull() ?: 0L
        } else 0L
        st.setProperty("testDate_$subId", today)
        st.setProperty("testBytes_$subId", (used + bytes.coerceAtLeast(0L)).toString())
        saveProps(stateFile, st)
    }

    // ---------- Pool / scores / catalog persistence ----------

    private fun writeNullable(out: DataOutputStream, value: String?) {
        if (value == null) {
            out.writeBoolean(false)
        } else {
            out.writeBoolean(true)
            out.writeUTF(value)
        }
    }

    private fun readNullable(inp: DataInputStream): String? =
        if (inp.readBoolean()) inp.readUTF() else null

    private fun poolFile(id: String) = File(dataDir, "pool_$id.bin")
    private fun scoresFile(id: String) = File(dataDir, "scores_$id.bin")
    private fun profilesRoot(): File = File(dataDir, "profiles")
    private fun profileDir(subscriptionId: String): File = File(profilesRoot(), subscriptionId)

    /** Shared atomic JSON store for incremental scheduler snapshots (per subscription/profile). */
    fun schedulerStateStore(): com.vapk.core.scheduler.SchedulerStateStore =
        com.vapk.core.scheduler.FileSchedulerStateStore(profilesDir = { profileDir(it) })
    private fun profilePoolFile(subscriptionId: String, profileId: String): File =
        File(profileDir(subscriptionId), "pool_$profileId.bin")
    private fun profileScoresFile(subscriptionId: String, profileId: String): File =
        File(profileDir(subscriptionId), "scores_$profileId.bin")
    private fun catalogFile(subscriptionId: String): File =
        File(profileDir(subscriptionId), "catalog.bin")

    private fun normalizedProfileId(profileId: String): String =
        if (NetworkProfile.isValidId(profileId)) profileId else NetworkProfile.DEFAULT_PROFILE_ID

    private fun profileLastUpdateKey(subscriptionId: String, profileId: String): String =
        "lastUpdate_${subscriptionId}_$profileId"

    fun currentProfileId(): String = DesktopNetworkProfile.currentProfileId()

    private fun writePoolFile(target: File, pool: CandidatePool) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
            out.writeInt(0x56504B31)
            out.writeInt(1)
            out.writeInt(pool.nodes.size)
            pool.nodes.forEach { n ->
                out.writeUTF(n.name)
                out.writeUTF(n.type)
                out.writeUTF(n.server)
                out.writeInt(n.port)
                writeNullable(out, n.uuid)
                writeNullable(out, n.password)
                writeNullable(out, n.cipher)
                out.writeBoolean(n.tls)
                writeNullable(out, n.servername)
                out.writeBoolean(n.skipCertVerify)
                writeNullable(out, n.network)
                writeNullable(out, n.wsPath)
                out.writeInt(n.wsHeaders.size)
                n.wsHeaders.forEach { (k, v) -> out.writeUTF(k); out.writeUTF(v) }
                writeNullable(out, n.flow)
                writeNullable(out, n.realityPublicKey)
                writeNullable(out, n.realityShortId)
                writeNullable(out, n.clientFingerprint)
                out.writeBoolean(n.udp)
                out.writeInt(n.raw.size)
                n.raw.forEach { (k, v) -> out.writeUTF(k); writeNullable(out, v?.toString()) }
            }
            out.writeInt(pool.groups.size)
            pool.groups.forEach { g ->
                out.writeUTF(g.name)
                out.writeUTF(g.type)
                out.writeInt(g.proxies.size); g.proxies.forEach { out.writeUTF(it) }
                out.writeInt(g.use.size); g.use.forEach { out.writeUTF(it) }
                writeNullable(out, g.url)
                val interval = g.interval
                out.writeBoolean(interval != null); if (interval != null) out.writeInt(interval)
                val tolerance = g.tolerance
                out.writeBoolean(tolerance != null); if (tolerance != null) out.writeInt(tolerance)
            }
            out.writeInt(pool.rules.size)
            pool.rules.forEach { out.writeUTF(it.raw) }
            out.writeInt(pool.duplicatesRemoved)
            out.writeInt(pool.warnings.size)
            pool.warnings.forEach { out.writeUTF(it) }
        }
        replaceFile(tmp, target)
    }

    private fun readBoundedCount(inp: DataInputStream, max: Int): Int {
        val count = inp.readInt()
        require(count in 0..max) { "invalid count $count" }
        return count
    }

    private fun readPoolFile(file: File): CandidatePool? {
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (inp.readInt() != 0x56504B31) return@use null
                val version = inp.readInt()
                if (version != 1) return@use null
                val nodes = ArrayList<ProxyNode>()
                repeat(readBoundedCount(inp, 10_000)) {
                    val name = inp.readUTF()
                    val type = inp.readUTF()
                    val server = inp.readUTF()
                    val port = inp.readInt()
                    val uuid = readNullable(inp)
                    val password = readNullable(inp)
                    val cipher = readNullable(inp)
                    val tls = inp.readBoolean()
                    val servername = readNullable(inp)
                    val skipCertVerify = inp.readBoolean()
                    val network = readNullable(inp)
                    val wsPath = readNullable(inp)
                    val headers = LinkedHashMap<String, String>()
                    repeat(readBoundedCount(inp, 256)) { headers[inp.readUTF()] = inp.readUTF() }
                    val flow = readNullable(inp)
                    val realityPublicKey = readNullable(inp)
                    val realityShortId = readNullable(inp)
                    val clientFingerprint = readNullable(inp)
                    val udp = inp.readBoolean()
                    val raw = LinkedHashMap<String, Any?>()
                    repeat(readBoundedCount(inp, 4096)) { raw[inp.readUTF()] = readNullable(inp) }
                    nodes.add(ProxyNode(
                        name = name, type = type, server = server, port = port,
                        uuid = uuid, password = password, cipher = cipher, tls = tls,
                        servername = servername, skipCertVerify = skipCertVerify,
                        network = network, wsPath = wsPath, wsHeaders = headers,
                        flow = flow, realityPublicKey = realityPublicKey,
                        realityShortId = realityShortId, clientFingerprint = clientFingerprint,
                        udp = udp, raw = raw,
                    ))
                }
                val groups = ArrayList<ProxyGroup>()
                repeat(readBoundedCount(inp, 2_000)) {
                    val name = inp.readUTF()
                    val type = inp.readUTF()
                    val proxies = List(readBoundedCount(inp, 10_000)) { inp.readUTF() }
                    val use = List(readBoundedCount(inp, 10_000)) { inp.readUTF() }
                    val url = readNullable(inp)
                    val interval = if (inp.readBoolean()) inp.readInt() else null
                    val tolerance = if (inp.readBoolean()) inp.readInt() else null
                    groups.add(ProxyGroup(name, type, proxies, use, url, interval, tolerance))
                }
                val rules = ArrayList<RoutingRule>()
                // Large provider rule sets (10k+ rules) are valid; still guard against absurd counts.
                repeat(readBoundedCount(inp, 250_000)) { RoutingRule.parse(inp.readUTF())?.let { r -> rules.add(r) } }
                val duplicates = inp.readInt()
                val warnings = List(readBoundedCount(inp, 10_000)) { inp.readUTF() }
                CandidatePool(nodes, groups, rules, duplicates, warnings)
            }
        }.getOrNull()
    }

    private fun writeScoresFile(target: File, scores: List<NodeScoreRecord>, withHeader: Boolean) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
            if (withHeader) {
                out.writeInt(0x56534B31)
                out.writeInt(1)
            }
            out.writeInt(scores.size)
            scores.forEach { s ->
                out.writeUTF(s.nodeKey)
                out.writeUTF(s.nodeName)
                out.writeDouble(s.speedMbps)
                out.writeLong(s.latencyMs)
                out.writeDouble(s.successRate)
                out.writeDouble(s.score)
                out.writeUTF(s.label)
                out.writeUTF(s.speedGrade)
                out.writeUTF(s.latencyGrade)
                out.writeBoolean(s.eligible)
                out.writeUTF(s.reason)
                out.writeLong(s.timestamp)
                out.writeBoolean(s.stable)
            }
        }
        replaceFile(tmp, target)
    }

    private fun readScoresFile(file: File, withHeader: Boolean): List<NodeScoreRecord> {
        if (!file.isFile) return emptyList()
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                if (withHeader) {
                    if (inp.readInt() != 0x56534B31) return@use emptyList()
                    if (inp.readInt() != 1) return@use emptyList()
                }
                List(readBoundedCount(inp, 200_000)) {
                    NodeScoreRecord(
                        nodeKey = inp.readUTF(),
                        nodeName = inp.readUTF(),
                        speedMbps = inp.readDouble(),
                        latencyMs = inp.readLong(),
                        successRate = inp.readDouble(),
                        score = inp.readDouble(),
                        label = inp.readUTF(),
                        speedGrade = inp.readUTF(),
                        latencyGrade = inp.readUTF(),
                        eligible = inp.readBoolean(),
                        reason = inp.readUTF(),
                        timestamp = inp.readLong(),
                        stable = inp.readBoolean(),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun loadProfilePool(subscriptionId: String, profileId: String): CandidatePool? =
        readPoolFile(profilePoolFile(subscriptionId, normalizedProfileId(profileId)))

    @Synchronized
    fun saveProfilePool(subscriptionId: String, profileId: String, pool: CandidatePool) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        val id = normalizedProfileId(profileId)
        writePoolFile(profilePoolFile(subscriptionId, id), pool)
        // Protect both the just-written profile and the actual current profile (if resolvable),
        // so a network/profile race can never evict the active profile.
        val current = runCatching { currentProfileId() }.getOrDefault(id)
        pruneProfiles(subscriptionId, current, extraProtected = setOf(id))
    }

    @Synchronized
    fun loadProfileScores(subscriptionId: String, profileId: String): List<NodeScoreRecord> =
        readScoresFile(profileScoresFile(subscriptionId, normalizedProfileId(profileId)), withHeader = true)

    @Synchronized
    fun saveProfileScores(subscriptionId: String, profileId: String, scores: List<NodeScoreRecord>) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        writeScoresFile(profileScoresFile(subscriptionId, normalizedProfileId(profileId)), scores, withHeader = true)
    }

    @Synchronized
    fun getProfileLastUpdate(subscriptionId: String, profileId: String): Long? =
        stateGet(profileLastUpdateKey(subscriptionId, normalizedProfileId(profileId)))
            ?.toLongOrNull()
            ?.takeIf { it > 0L }

    @Synchronized
    fun setProfileLastUpdate(subscriptionId: String, profileId: String, timestamp: Long?) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        stateSet(profileLastUpdateKey(subscriptionId, normalizedProfileId(profileId)), timestamp?.toString())
    }

    @Synchronized
    fun clearProfile(subscriptionId: String, profileId: String) {
        val id = normalizedProfileId(profileId)
        profilePoolFile(subscriptionId, id).delete()
        profileScoresFile(subscriptionId, id).delete()
        File(profileDir(subscriptionId), "scheduler_$id.json").delete()
        val st = loadProps(stateFile)
        st.remove(profileLastUpdateKey(subscriptionId, id))
        saveProps(stateFile, st)
    }

    private fun loadLegacyPool(subscriptionId: String): CandidatePool? = readPoolFile(poolFile(subscriptionId))

    private fun loadLegacyScores(subscriptionId: String): List<NodeScoreRecord> =
        readScoresFile(scoresFile(subscriptionId), withHeader = false)

    private fun loadLegacyLastUpdate(subscriptionId: String): Long =
        stateGet("lastUpdate_$subscriptionId")?.toLongOrNull()?.takeIf { it > 0L } ?: 0L

    @Synchronized
    fun loadSeedSnapshot(subscriptionId: String, excludeProfileId: String): SeedSnapshot? {
        val exclude = normalizedProfileId(excludeProfileId)
        data class Candidate(val timestamp: Long, val orderKey: String, val seed: SeedSnapshot)

        val candidates = ArrayList<Candidate>()
        profileDir(subscriptionId).listFiles().orEmpty().forEach { file ->
            val name = file.name
            if (!name.startsWith("pool_") || !name.endsWith(".bin")) return@forEach
            val pid = name.removePrefix("pool_").removeSuffix(".bin")
            if (!NetworkProfile.isValidId(pid) || pid == exclude) return@forEach
            val pool = readPoolFile(file) ?: return@forEach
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
        val pool = readPoolFile(catalogFile(subscriptionId)) ?: return NodeCatalogSnapshot()
        return NodeCatalogSnapshot(nodes = pool.nodes, groups = pool.groups, rules = pool.rules)
    }

    @Synchronized
    fun saveNodeCatalog(subscriptionId: String, snapshot: NodeCatalogSnapshot) {
        if (schedulerStateStore().isSubscriptionTombstoned(subscriptionId)) return
        writePoolFile(catalogFile(subscriptionId), snapshot.toCandidatePool())
    }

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
            if (!name.startsWith("pool_") || !name.endsWith(".bin")) return@mapNotNull null
            val pid = name.removePrefix("pool_").removeSuffix(".bin")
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
        val st = loadProps(stateFile)
        expired.forEach { pid ->
            File(dir, "pool_$pid.bin").delete()
            File(dir, "scores_$pid.bin").delete()
            File(dir, "scheduler_$pid.json").delete()
            st.remove(profileLastUpdateKey(subscriptionId, pid))
        }
        saveProps(stateFile, st)
    }

    @Synchronized
    fun loadEffectivePool(subscriptionId: String): CandidatePool? {
        val profileId = currentProfileId()
        return loadProfilePool(subscriptionId, profileId)
            ?: loadSeedSnapshot(subscriptionId, profileId)?.pool
    }

    @Synchronized
    fun loadPool(id: String): CandidatePool? = loadEffectivePool(id)

    @Synchronized
    fun savePool(id: String, pool: CandidatePool) {
        saveProfilePool(id, currentProfileId(), pool)
    }

    @Synchronized
    fun loadScores(id: String): List<NodeScoreRecord> =
        loadProfileScores(id, currentProfileId())

    @Synchronized
    fun saveScores(id: String, scores: List<NodeScoreRecord>) {
        saveProfileScores(id, currentProfileId(), scores)
    }

    fun newSubscription(name: String, url: String): SubscriptionConfig = SubscriptionConfig(
        id = UUID.randomUUID().toString(),
        name = name.ifBlank { "订阅" },
        url = url,
        ruleMode = RuleMode.GFWLIST_GEOSITE,
        preserveProviderRules = true,
    )
}
