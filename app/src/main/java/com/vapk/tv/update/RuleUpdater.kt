package com.vapk.tv.update

import android.content.Context
import com.vapk.core.rules.RuleAssetUpdater
import com.vapk.tv.data.AppRepository
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.service.VapkVpnService
import com.vapk.tv.xray.XrayAssets

data class RuleUpdateResult(
    val gfwlistUpdated: Boolean,
    val geositeUpdated: Boolean,
    val message: String,
)

/**
 * Android adapter around the shared core RuleAssetUpdater. Only platform-specific bundled
 * asset bootstrap and timestamp persistence stay here.
 */
object RuleUpdater {
    fun update(context: Context): RuleUpdateResult {
        runCatching { XrayAssets.ensure(context) }
        if (!VapkRuntime.state().connected) {
            return RuleUpdateResult(
                gfwlistUpdated = false,
                geositeUpdated = false,
                message = "请先连接后再通过代理更新分流规则（当前继续使用内置规则）",
            )
        }
        val prefs = AppRepository.loadPreferences()
        val result = RuleAssetUpdater.update(
            gfwlistUrl = prefs.gfwlistUrl,
            geositeUrl = prefs.geositeUrl,
            gfwlistFile = AppRepository.gfwlistFile(),
            geositeFile = AppRepository.geositeFile(),
            socksPort = VapkVpnService.SOCKS_PORT,
        )
        if (result.gfwlistUpdated || result.geositeUpdated) {
            AppRepository.setRuleUpdatedAt(System.currentTimeMillis())
        }
        return RuleUpdateResult(result.gfwlistUpdated, result.geositeUpdated, result.message)
    }
}
