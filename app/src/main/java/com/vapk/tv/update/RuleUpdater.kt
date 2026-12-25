package com.vapk.tv.update

import android.content.Context
import com.vapk.core.rules.RuleAssetUpdater
import com.vapk.tv.data.AppRepository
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
        val prefs = AppRepository.loadPreferences()
        val result = RuleAssetUpdater.update(
            gfwlistUrl = prefs.gfwlistUrl,
            geositeUrl = prefs.geositeUrl,
            gfwlistFile = AppRepository.gfwlistFile(),
            geositeFile = AppRepository.geositeFile(),
        )
        if (result.gfwlistUpdated || result.geositeUpdated) {
            AppRepository.setRuleUpdatedAt(System.currentTimeMillis())
        }
        return RuleUpdateResult(result.gfwlistUpdated, result.geositeUpdated, result.message)
    }
}
