package com.vapk.core.profile

/**
 * Result of resolving the current physical network profile. Platform adapters must not fold
 * NoNetwork/Failed into DEFAULT_PROFILE_ID: scheduler state and pools are only read/written when
 * the profile is actually Resolved.
 */
sealed interface ProfileResolution {
    data class Resolved(val profileId: String) : ProfileResolution
    data class NoNetwork(val reason: String? = null) : ProfileResolution
    data class Failed(val reason: String? = null) : ProfileResolution
}
