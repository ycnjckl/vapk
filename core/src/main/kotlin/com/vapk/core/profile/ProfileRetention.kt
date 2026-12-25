package com.vapk.core.profile

data class ProfileMeta(
    val profileId: String,
    val lastUpdatedAt: Long? = null,
)

/** Decides which old network profiles to drop once one subscription exceeds the limit. */
object ProfileRetention {
    fun selectExpired(
        profiles: List<ProfileMeta>,
        currentProfileId: String,
        maxProfiles: Int = NetworkProfile.MAX_PROFILES,
    ): Set<String> = selectExpired(profiles, currentProfileId, maxProfiles, emptySet())

    /**
     * Same as [selectExpired], additionally protecting [extraProtectedIds] (e.g. the profile
     * just written) while still respecting the overall limit by evicting other oldest profiles.
     */
    fun selectExpired(
        profiles: List<ProfileMeta>,
        currentProfileId: String,
        maxProfiles: Int,
        extraProtectedIds: Set<String>,
    ): Set<String> {
        val limit = maxProfiles.coerceAtLeast(1)
        val distinct = profiles.distinctBy { it.profileId }
        if (distinct.size <= limit) return emptySet()
        val present = distinct.map { it.profileId }.toSet()
        val sorted = distinct.sortedWith(
            compareByDescending<ProfileMeta> { it.lastUpdatedAt ?: 0L }
                .thenBy { it.profileId },
        )
        val keep = LinkedHashSet<String>()
        // Only protect the current profile when it is actually present; otherwise all slots
        // remain available for real history entries. Protection never exceeds the hard limit.
        if (currentProfileId in present && keep.size < limit) keep.add(currentProfileId)
        extraProtectedIds.filter { it in present && it !in keep }.sorted().forEach {
            if (keep.size < limit) keep.add(it)
        }
        for (item in sorted) {
            if (keep.size >= limit) break
            keep.add(item.profileId)
        }
        return present.filter { it !in keep }.toSet()
    }
}
