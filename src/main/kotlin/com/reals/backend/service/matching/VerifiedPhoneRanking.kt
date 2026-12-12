package com.reals.backend.service.matching

import com.reals.backend.config.MatchmakingRankingMode
import com.reals.backend.config.MatchmakingRankingProperties
import com.reals.backend.config.VerifiedPhoneRankingMode
import com.reals.backend.repository.MatchmakingPreferenceRepository
import com.reals.backend.service.phone.PhoneVerificationBenefits
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Service
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.ln1p

internal fun satisfiedDirections(prefersA: Boolean, prefersB: Boolean, verifiedA: Boolean, verifiedB: Boolean): Int {
    val forward = if (prefersA && verifiedB) 1 else 0
    val reverse = if (prefersB && verifiedA) 1 else 0
    return forward + reverse
}

@Service
class VerifiedPhoneRanking(
    private val config: MatchmakingRankingProperties,
    private val preferences: MatchmakingPreferenceRepository,
    private val benefits: PhoneVerificationBenefits,
    private val metrics: MeterRegistry
) {
    fun weights(anchor: UUID, partners: List<UUID>): Map<UUID, Double> {
        val mode = config.verifiedPhone.mode
        if (partners.size < 2 || mode == VerifiedPhoneRankingMode.OFF ||
            config.mode != MatchmakingRankingMode.PROBABILISTIC_WEIGHTED || !benefits.enabled()) return emptyMap()

        val start = System.nanoTime()
        val ids = partners + anchor
        val optedIn = preferences.optedIn(ids)
        val verified = if (optedIn.isEmpty()) emptySet() else benefits.verifiedUsers(ids)
        metrics.timer("reals.matchmaking.verified_phone.lookup", "mode", mode.name)
            .record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
        val unitWeight = ln1p(config.verifiedPhone.relativeBonus)
        return partners.associateWith { partner ->
            val directions = satisfiedDirections(anchor in optedIn, partner in optedIn, anchor in verified, partner in verified)
            val weight = directions * unitWeight
            metrics.summary("reals.matchmaking.verified_phone.log_weight", "directions", directions.toString(), "mode", mode.name)
                .record(weight)
            if (mode == VerifiedPhoneRankingMode.ACTIVE) weight else 0.0
        }
    }
}
