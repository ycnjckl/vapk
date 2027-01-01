package com.vapk.tv.data

/** How VpnService decides which apps use the tunnel. */
enum class VpnAppMode(val storedValue: String) {
    /** Default: every app uses the VPN except the apps in the bypass list. */
    ALL_APPS_EXCEPT_BYPASS("all_except_bypass"),

    /** Advanced: only apps in the selected proxy list use the VPN; all others go direct. */
    ONLY_SELECTED("only_selected");

    companion object {
        fun fromStored(value: String?): VpnAppMode =
            values().firstOrNull { it.storedValue == value } ?: ALL_APPS_EXCEPT_BYPASS
    }
}
