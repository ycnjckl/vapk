package com.vapk.core.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileRetentionTest {
    private fun id(n: Int) = n.toString().padStart(16, '0')

    @Test
    fun keepsCurrentAndMostRecentlyUsedProfilesWithinLimit() {
        val profiles = (1..5).map { i -> ProfileMeta(profileId = id(i), lastUpdatedAt = i * 10L) }
        val current = id(1)
        val expired = ProfileRetention.selectExpired(profiles, current, maxProfiles = 3)
        // limit 3: current + newest two (5,4) kept; 3 and 2 expired.
        assertEquals(setOf(id(2), id(3)), expired)
    }

    @Test
    fun defaultLimitIsTwelveAndThirteenDropsOldest() {
        val profiles = (1..13).map { i -> ProfileMeta(profileId = id(i), lastUpdatedAt = i.toLong()) }
        val expired = ProfileRetention.selectExpired(profiles, id(1))
        // Current id(1) is protected even though oldest; id(2) is the only expired entry.
        assertEquals(setOf(id(2)), expired)
    }

    @Test
    fun extraProtectedProfileIsKeptWithinLimitAndNextOldestEvicted() {
        val profiles = (1..5).map { i -> ProfileMeta(profileId = id(i), lastUpdatedAt = i.toLong()) }
        val expired = ProfileRetention.selectExpired(
            profiles = profiles,
            currentProfileId = id(1),
            maxProfiles = 3,
            extraProtectedIds = setOf(id(2)),
        )
        // Keep current(1) + extra protected(2) + newest(5); evict 3 and 4.
        assertEquals(setOf(id(3), id(4)), expired)
    }

    @Test
    fun protectedSetNeverExceedsMaxProfiles() {
        val profiles = (1..5).map { i -> ProfileMeta(profileId = id(i), lastUpdatedAt = i.toLong()) }
        val expired = ProfileRetention.selectExpired(
            profiles = profiles,
            currentProfileId = id(1),
            maxProfiles = 2,
            extraProtectedIds = setOf(id(2), id(3)),
        )
        // Keep current(1) + first protected(2); remaining 3,4,5 expire despite extra protected.
        assertEquals(setOf(id(3), id(4), id(5)), expired)
    }

    @Test
    fun missingCurrentDoesNotConsumeRetentionSlot() {
        val profiles = (1..3).map { i -> ProfileMeta(profileId = id(i), lastUpdatedAt = i.toLong()) }
        // Current id not present: all 3 slots should go to real profiles (3,2,1 kept; none expired).
        assertEquals(emptySet<String>(), ProfileRetention.selectExpired(profiles, id(99), maxProfiles = 3))
        val expired = ProfileRetention.selectExpired(profiles, id(99), maxProfiles = 1)
        assertEquals(setOf(id(1), id(2)), expired)
    }

    @Test
    fun nullTimestampsTieBreakByProfileIdAndHandleDuplicatesAndEmpty() {
        val profiles = listOf(
            ProfileMeta(id(3), null),
            ProfileMeta(id(2), null),
            ProfileMeta(id(2), null),
            ProfileMeta(id(1), 50L),
        )
        val expired = ProfileRetention.selectExpired(profiles, id(1), maxProfiles = 2)
        // current 1 + tie-break smaller id 2 kept; 3 expired.
        assertEquals(setOf(id(3)), expired)
        assertEquals(emptySet<String>(), ProfileRetention.selectExpired(emptyList(), id(1), maxProfiles = 2))
    }
}
