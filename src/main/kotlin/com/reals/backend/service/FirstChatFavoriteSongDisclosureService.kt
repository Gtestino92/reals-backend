package com.reals.backend.service

import com.reals.backend.domain.Chat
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
 * Disclosure additionally requires, evaluated without locks or writes at the response's [now]:
 * an `ACTIVE` First Chat with no due terminal outcome, an unblocked pair, no decision-only state and
 * no pending mutual cancellation. The song comes only from fresh local metadata through
 * [FavoriteSongs.visible]; removed, stale or disabled selections stay absent and no provider
 * request is made.
 */
@Service
class FirstChatFavoriteSongDisclosureService(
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
        if (!chatLifecycleService.isFirstChatOpenAt(chat, now)) return null
        if (userBlockService.isBlockedPair(viewerId, partnerId)) return null
        if (firstChatDecisionPolicyService.isDecisionOnly(chat)) return null
        if (chatLifecycleService.hasPendingMutualCancellation(chat.id)) return null
        return favoriteSongs.visible(partnerProfileId)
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
