package com.vapk.core.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRefreshCooldownTest {
    @Test
    fun blocksSameProfileWithinCooldownAndAllowsAfterOrForOtherProfile() {
        val cooldown = ProfileRefreshCooldown(5 * 60_000L)
        assertFalse(cooldown.isBlocked("sub", "a", 1000L))
        cooldown.record("sub", "a", 1000L)
        assertTrue(cooldown.isBlocked("sub", "a", 1000L))
        assertTrue(cooldown.isBlocked("sub", "a", 1000L + 299_999L))
        assertFalse(cooldown.isBlocked("sub", "a", 1000L + 300_000L))
        assertFalse(cooldown.isBlocked("sub", "b", 1001L))
        assertFalse(cooldown.isBlocked("other", "a", 1001L))
    }

    @Test
    fun clockRollbackIsTreatedAsBlockedUntilTimeCatchesUp() {
        val cooldown = ProfileRefreshCooldown(1000L)
        cooldown.record("sub", "a", 5000L)
        assertTrue(cooldown.isBlocked("sub", "a", 4000L))
        assertEquals(1000L, cooldown.remainingMs("sub", "a", 4000L))
    }

    @Test
    fun clearSubscriptionRemovesOnlyThatSubscriptionsEntries() {
        val cooldown = ProfileRefreshCooldown(1000L)
        cooldown.record("sub", "a", 100L)
        cooldown.record("sub2", "a", 100L)
        cooldown.clearSubscription("sub")
        assertFalse(cooldown.isBlocked("sub", "a", 200L))
        assertTrue(cooldown.isBlocked("sub2", "a", 200L))
    }
}
