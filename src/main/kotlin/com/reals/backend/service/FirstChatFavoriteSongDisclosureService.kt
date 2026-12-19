package com.reals.backend.service

import com.reals.backend.domain.Chat
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.ProfileStatus
import com.reals.backend.domain.UserStatus
import com.reals.backend.repository.AccountAccessStateRepository
import com.reals.backend.repository.ChatRepository
import com.reals.backend.repository.MatchRepository
import com.reals.backend.repository.ProfileRepository
import com.reals.backend.service.music.FavoriteSongs
import com.reals.backend.service.music.Song
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Read-only, viewer-scoped disclosure of the partner's favorite song during an ordinary active
 * First Chat.
 *
 * The viewer becomes eligible after their own first successful guidance progression request,
 * independently of the partner, derived from the authoritative guidance state (see
 * [hasRequestedGuidanceProgression]). Missing guidance never discloses.
 *
 * The song is read first from fresh local metadata ([FavoriteSongs.visible]; removed, stale or
 * disabled selections stay absent, no provider request). Every other condition is then re-read
 * from committed state, not from the [Chat] the caller loaded earlier, so any transition committed
 * before the song lookup suppresses disclosure. Without locks or writes, at the response's [now]:
 * the First Chat is `ACTIVE` with no due terminal outcome, the match is `CHAT_ACTIVE`, both
 * participants have an `ACTIVE` account without an effective ban and an `ACTIVE` profile, the pair
 * is not blocked, the chat is not decision-only and no mutual cancellation is pending. A change
 * committed after these reads can still race one response, as with any unlocked read.
 */
@Service
class FirstChatFavoriteSongDisclosureService(
    private val chatRepository: ChatRepository,
    private val matchRepository: MatchRepository,
    private val profileRepository: ProfileRepository,
    private val accountAccessStateRepository: AccountAccessStateRepository,
    private val chatLifecycleService: ChatLifecycleService,
    private val firstChatDecisionPolicyService: FirstChatDecisionPolicyService,
    private val userBlockService: UserBlockService,
    private val favoriteSongs: FavoriteSongs
) {

    fun partnerFavoriteSong(
        chat: Chat,
        viewerId: UUID,
        partnerId: UUID,
        partnerProfileId: UUID,
        guidance: FirstChatGuidanceState?,
        now: OffsetDateTime
    ): Song? {
        if (guidance == null || !hasRequestedGuidanceProgression(guidance)) return null
        val song = favoriteSongs.visible(partnerProfileId) ?: return null

        val current = chatRepository.findById(chat.id).orElse(null) ?: return null
        if (!chatLifecycleService.isFirstChatOpenAt(current, now)) return null
        if (matchRepository.findById(current.matchId).orElse(null)?.state != MatchState.CHAT_ACTIVE) return null
        if (!isEligibleParticipant(viewerId, now) || !isEligibleParticipant(partnerId, now)) return null
        if (userBlockService.isBlockedPair(viewerId, partnerId)) return null
        if (firstChatDecisionPolicyService.isDecisionOnly(current)) return null
        if (chatLifecycleService.hasPendingMutualCancellation(current.id)) return null
        return song
    }

    private fun isEligibleParticipant(
        userId: UUID,
        now: OffsetDateTime
    ): Boolean {
        val account = accountAccessStateRepository.findById(userId, now)
        if (account?.status != UserStatus.ACTIVE || account.hasEffectiveBan) return false
        return profileRepository.findByUserId(userId)?.status == ProfileStatus.ACTIVE
    }

    companion object {
        /**
         * The viewer has made at least one successful progression request: a later question is
         * active (advancing requires both requests), the viewer's request on the first question
         * is pending, or guidance is completed (including a single-question configuration).
         */
        fun hasRequestedGuidanceProgression(guidance: FirstChatGuidanceState): Boolean =
            guidance.completed ||
                guidance.questionOrdinal > 1 ||
                guidance.myNextRequested
    }
}
