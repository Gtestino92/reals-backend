package com.reals.backend.service

import com.reals.backend.domain.Chat
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.UserStatus
import com.reals.backend.repository.AccountAccessStateRepository
import com.reals.backend.repository.ChatRepository
import com.reals.backend.repository.MatchRepository
import com.reals.backend.service.music.FavoriteSongs
import com.reals.backend.service.music.Song
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Read-only, viewer-scoped disclosure of the partner's favorite song during an ordinary active
 * First Chat.
 *
 * Both participants become eligible together at the shared guidance transition (see
 * [hasSharedGuidanceProgression]); one participant's pending request on the first question does
 * not authorize either side. Missing guidance never discloses.
 *
 * The song is read first from fresh local metadata ([FavoriteSongs.visible]; removed, stale or
 * disabled selections stay absent, no provider request). Every other condition is then re-read
 * from committed state, not from the [Chat] the caller loaded earlier, so any transition committed
 * before the song lookup suppresses disclosure. Without locks or writes, at the response's [now]:
 * the First Chat is `ACTIVE` with no due terminal outcome, the match is `CHAT_ACTIVE`, both
 * participants have an `ACTIVE` account without an effective ban, the pair is not blocked, the
 * chat is not decision-only and no mutual cancellation is pending. Profile activation status is
 * not a condition. A change committed after these reads can still race one response, as with any
 * unlocked read.
 */
@Service
class FirstChatFavoriteSongDisclosureService(
    private val chatRepository: ChatRepository,
    private val matchRepository: MatchRepository,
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
        if (guidance == null || !hasSharedGuidanceProgression(guidance)) return null
        val song = favoriteSongs.visible(partnerProfileId) ?: return null

        val current = chatRepository.findById(chat.id).orElse(null) ?: return null
        if (!chatLifecycleService.isFirstChatOpenAt(current, now)) return null
        if (matchRepository.findById(current.matchId).orElse(null)?.state != MatchState.CHAT_ACTIVE) return null
        if (!hasEligibleAccount(viewerId, now) || !hasEligibleAccount(partnerId, now)) return null
        if (userBlockService.isBlockedPair(viewerId, partnerId)) return null
        if (firstChatDecisionPolicyService.isDecisionOnly(current)) return null
        if (chatLifecycleService.hasPendingMutualCancellation(current.id)) return null
        return song
    }

    /** Profile activation status deliberately does not restrict an otherwise authorized chat. */
    private fun hasEligibleAccount(
        userId: UUID,
        now: OffsetDateTime
    ): Boolean {
        val account = accountAccessStateRepository.findById(userId, now)
        return account?.status == UserStatus.ACTIVE && !account.hasEffectiveBan
    }

    companion object {
        /**
         * Both participants have completed a shared guidance transition: a later question is
         * active, or guidance is completed (each requires both requests, including a
         * single-question configuration). A unilateral pending request never qualifies.
         */
        fun hasSharedGuidanceProgression(guidance: FirstChatGuidanceState): Boolean =
            guidance.completed || guidance.questionOrdinal > 1
    }
}
