package com.reals.backend.service.matching

import com.reals.backend.config.*
import com.reals.backend.repository.MatchmakingPreferenceRepository
import com.reals.backend.service.PenaltyService
import com.reals.backend.service.UserService
import java.time.Clock
import java.time.OffsetDateTime
import com.reals.backend.service.exception.*
import com.reals.backend.service.phone.PhoneVerificationService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class MatchmakingPreferenceSettings(val verifiedPhonePreferenceAvailable: Boolean, val preferVerifiedPhone: Boolean)

@Service
class MatchmakingPreferences(
    private val users: UserService,
    private val penalties: PenaltyService,
    private val clock: Clock,
    private val preferences: MatchmakingPreferenceRepository,
    private val ranking: MatchmakingRankingProperties,
    private val phones: PhoneVerificationService
) {
    private fun available() = ranking.mode == MatchmakingRankingMode.PROBABILISTIC_WEIGHTED &&
        ranking.verifiedPhone.mode != VerifiedPhoneRankingMode.OFF && phones.available()

    @Transactional(readOnly = true)
    fun get(userId: UUID) = MatchmakingPreferenceSettings(available(), userId in preferences.optedIn(listOf(userId)))

    @Transactional
    fun update(userId: UUID, enabled: Boolean): MatchmakingPreferenceSettings {
        users.lockActiveUserOrThrow(userId, "Update matchmaking preferences")
        if (penalties.resolveEffectiveBan(userId, OffsetDateTime.now(clock)) != null) {
            throw DomainConflictException(DomainErrorCode.ACTIVE_PENALTY, "Matchmaking preferences are unavailable during an account ban")
        }
        val available = available()
        if (enabled && !available) throw DomainConflictException(
            DomainErrorCode.VERIFIED_PHONE_PREFERENCE_UNAVAILABLE, "Verified phone preference is unavailable"
        )
        preferences.set(userId, enabled)
        return MatchmakingPreferenceSettings(available, enabled)
    }
}
