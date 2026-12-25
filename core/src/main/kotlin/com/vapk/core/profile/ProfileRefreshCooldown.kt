package com.vapk.core.profile

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-subscription/profile refresh attempt cooldown shared by Android and Desktop scheduling.
 * Prevents failed/seed-only profile refreshes from consuming quota every health-check tick.
 */
class ProfileRefreshCooldown(private val cooldownMs: Long) {
    private val attempts = ConcurrentHashMap<String, Long>()

    fun isBlocked(subscriptionId: String, profileId: String, now: Long): Boolean {
        val last = attempts[key(subscriptionId, profileId)] ?: return false
        return now < last || now - last < cooldownMs
    }

    fun remainingMs(subscriptionId: String, profileId: String, now: Long): Long {
        val last = attempts[key(subscriptionId, profileId)] ?: return 0L
        if (now < last) return cooldownMs
        return (last + cooldownMs - now).coerceAtLeast(0L)
    }

    fun record(subscriptionId: String, profileId: String, now: Long) {
        attempts[key(subscriptionId, profileId)] = now
    }

    fun clearSubscription(subscriptionId: String) {
        val prefix = "$subscriptionId|"
        attempts.keys.removeIf { it.startsWith(prefix) }
    }

    private fun key(subscriptionId: String, profileId: String): String = "$subscriptionId|$profileId"
}
