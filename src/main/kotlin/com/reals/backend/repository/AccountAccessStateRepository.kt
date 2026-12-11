package com.reals.backend.repository

import com.reals.backend.domain.UserAuthOrigin
import com.reals.backend.domain.UserStatus
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Minimal account state needed to admit an authenticated request.
 *
 * [hasEffectiveBan] uses the same predicate as `PenaltyRepository.findEffectiveBans`: an active
 * permanent ban, or an active temporary ban whose `expires_at` is strictly after `now`. Callers that
 * need the ban type or expiry still resolve it through `AccountBanPolicyService`.
 */
data class AccountAccessState(
    val userId: UUID,
    val status: UserStatus,
    val authOrigin: UserAuthOrigin?,
    val hasEffectiveBan: Boolean
)

interface AccountAccessStateRepository {
    /** Reads one account and its effective-ban existence in a single statement. */
    fun findByFirebaseUid(firebaseUid: String, now: OffsetDateTime): AccountAccessState?

    /** Reads one account and its effective-ban existence in a single statement. */
    fun findById(userId: UUID, now: OffsetDateTime): AccountAccessState?
}
