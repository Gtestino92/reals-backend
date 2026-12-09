package com.reals.backend.integration.service

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatExitRequestStatus
import com.reals.backend.domain.ChatMessageReactionType
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.SecondChatResolutionRequestStatus
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.integration.BaseIT
import com.reals.backend.service.ChatService
import com.reals.backend.service.SecondChatConversationLifecycleService.CompletionDecision
import com.reals.backend.service.SecondChatConversationLifecycleService.CompletionDecisionResult
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Corrective lifecycle coverage (R01-R07): First Chat scheduler revalidation, canonical
 * Second Chat precedence against business deadlines, message admission at exact boundaries and
 * HEART as a non-activity write. All clocks are explicit; no test sleeps. Services that read the
 * application [Clock] (ordinary exits) are driven by the controlled clock below; it falls back to
 * wall time only for tests that pass explicit timestamps instead. Commit-boundary behaviour over
 * HTTP is covered by `ChatLifecycleCommitBoundaryIntegrationTest`.
 */
@TestPropertySource(properties = ["user-reliability.enabled=true"])
class ChatLifecycleCorrectiveIntegrationTest : BaseIT() {

    @MockitoBean
    private lateinit var clock: Clock

    private val controlledInstant = AtomicReference<Instant?>(null)

    @BeforeEach
    fun configureClock() {
        controlledInstant.set(null)
        Mockito.`when`(clock.zone).thenReturn(ZoneOffset.UTC)
        Mockito.`when`(clock.instant()).thenAnswer { controlledInstant.get() ?: Instant.now() }
    }

    // ---------------------------------------------------------------- First Chat (R01 / R02)

    @Test
    fun `first chat scheduler skips a stale inactivity candidate after a newer message`() {
        val setup = createMatchWithFirstChat("corrective-stale-inactivity")
        val base = startedAt(setup.firstChatId).plusMinutes(4).withNano(0)
        sendMessageOrThrow(setup.firstChatId, setup.userAId, "Sigo aquí", base)

        // The original inactivity deadline (startedAt + 5min) passed, but the message moved it.
        assertFalse(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(1).plusSeconds(1)))
        assertFalse(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(5).minusNanos(1_000)))
        assertEquals(ChatStatus.ACTIVE, chatStatus(setup.firstChatId))
        assertEquals(0, chatEndedAuditCount(setup.firstChatId))
        assertEquals(0, firstChatReliabilityEventCount(setup.firstChatId))
        assertEquals(MatchState.CHAT_ACTIVE, matchRepository.findById(setup.matchId).orElseThrow().state)

        assertTrue(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(5)))
        val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chat.endedReason)
        assertEquals(1, chatEndedAuditCount(setup.firstChatId))
        assertEquals(2, firstChatReliabilityEventCount(setup.firstChatId))

        // Repeated scheduler processing is a no-op.
        assertFalse(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(6)))
        assertEquals(1, chatEndedAuditCount(setup.firstChatId))
        assertEquals(2, firstChatReliabilityEventCount(setup.firstChatId))
    }

    @Test
    fun `first chat earlier absolute timeout wins over a later inactivity deadline`() {
        val setup = createMatchWithFirstChat("corrective-timeout-first")
        val base = startedAt(setup.firstChatId).plusMinutes(1).withNano(0)
        sendMessageOrThrow(setup.firstChatId, setup.userAId, "Hola", base)
        chatRepository.updateTimeoutAt(setup.firstChatId, base.plusMinutes(3))

        // Inactivity is due at base + 5min, but the timeout was due first at base + 3min.
        assertTrue(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(6)))

        val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
    }

    @Test
    fun `first chat earlier inactivity wins over a later absolute timeout`() {
        val setup = createMatchWithFirstChat("corrective-inactivity-first")
        val base = startedAt(setup.firstChatId).plusMinutes(1).withNano(0)
        sendMessageOrThrow(setup.firstChatId, setup.userAId, "Hola", base)
        chatRepository.updateTimeoutAt(setup.firstChatId, base.plusMinutes(8))

        assertTrue(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(9)))

        assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chatRepository.findById(setup.firstChatId).orElseThrow().endedReason)
    }

    @Test
    fun `first chat equal deadlines resolve as absolute timeout`() {
        val setup = createMatchWithFirstChat("corrective-equal-first")
        val base = startedAt(setup.firstChatId).plusMinutes(1).withNano(0)
        sendMessageOrThrow(setup.firstChatId, setup.userAId, "Hola", base)
        chatRepository.updateTimeoutAt(setup.firstChatId, base.plusMinutes(5))

        assertTrue(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, base.plusMinutes(5)))

        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chatRepository.findById(setup.firstChatId).orElseThrow().endedReason)
    }

    @Test
    fun `first chat message immediately before inactivity deadline is accepted`() {
        val setup = createMatchWithFirstChat("corrective-before-inactivity")
        val base = startedAt(setup.firstChatId).plusMinutes(1).withNano(0)
        sendMessageOrThrow(setup.firstChatId, setup.userAId, "Hola", base)

        val result = send(setup.firstChatId, setup.userBId, "Justo a tiempo", base.plusMinutes(5).minusNanos(1_000))

        assertTrue(result is ChatService.SendMessageResult.Sent)
        assertEquals(ChatStatus.ACTIVE, chatStatus(setup.firstChatId))
    }

    @Test
    fun `first chat message exactly at and after inactivity deadline applies abandonment and is rejected`() {
        val atDeadline = createMatchWithFirstChat("corrective-at-inactivity")
        val base = startedAt(atDeadline.firstChatId).plusMinutes(1).withNano(0)
        sendMessageOrThrow(atDeadline.firstChatId, atDeadline.userAId, "Hola", base)

        val rejected = send(atDeadline.firstChatId, atDeadline.userBId, "Tarde", base.plusMinutes(5))

        assertRejected(rejected, DomainErrorCode.CHAT_ABANDONED)
        val chat = chatRepository.findById(atDeadline.firstChatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chat.endedReason)
        assertEquals(1, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(atDeadline.firstChatId).size)
        assertEquals(MatchState.EXPIRED, matchRepository.findById(atDeadline.matchId).orElseThrow().state)

        // A later write sees the persisted terminal state and changes nothing.
        assertThrows(DomainConflictException::class.java) {
            send(atDeadline.firstChatId, atDeadline.userBId, "Más tarde", base.plusMinutes(6))
        }.also { assertEquals(DomainErrorCode.CHAT_ABANDONED, it.code) }
        assertEquals(1, chatEndedAuditCount(atDeadline.firstChatId))
    }

    @Test
    fun `first chat message after an expired absolute timeout in decision-only state resolves the expiry first`() {
        val setup = createMatchWithFirstChat("corrective-decision-only-expiry")
        chatService.recordChatDecision(setup.matchId, setup.userAId, com.reals.backend.domain.ChatContinueDecision.APPROVED)
        val timeoutAt = startedAt(setup.firstChatId).plusMinutes(2).withNano(0)
        chatRepository.updateTimeoutAt(setup.firstChatId, timeoutAt)

        // Decision-only would reject the write, but the earlier-due expiry is resolved first.
        assertRejected(send(setup.firstChatId, setup.userBId, "Hola", timeoutAt), DomainErrorCode.CHAT_EXPIRED)
        assertEquals(ChatStatus.EXPIRED, chatStatus(setup.firstChatId))
    }

    // ---------------------------------------------------------------- HEART (R06)

    @Test
    fun `heart is not activity and an expired first chat deadline rejects it without persisting a transition`() {
        val setup = createMatchWithFirstChat("corrective-heart")
        val base = startedAt(setup.firstChatId).plusMinutes(1).withNano(0)
        val target = sendMessageOrThrow(setup.firstChatId, setup.userBId, "¿Te gusta el café?", base)
        val other = sendMessageOrThrow(setup.firstChatId, setup.userBId, "¿Y el té?", base.plusSeconds(1))

        val reacted = chatService.putMessageReaction(
            chatId = setup.firstChatId,
            messageId = other.id,
            userId = setup.userAId,
            reactionType = ChatMessageReactionType.HEART,
            now = base.plusMinutes(4)
        )
        assertEquals(ChatMessageReactionType.HEART, reacted.reactionType)
        // The reaction did not extend the inactivity deadline.
        assertEquals(base.plusSeconds(1).toInstant(), chatRepository.findById(setup.firstChatId).orElseThrow().lastMessageAt?.toInstant())

        // Duplicate HEART is an idempotent replay.
        assertEquals(
            other.id,
            chatService.putMessageReaction(setup.firstChatId, other.id, setup.userAId, ChatMessageReactionType.HEART, base.plusMinutes(4)).id
        )

        assertThrows(DomainConflictException::class.java) {
            chatService.putMessageReaction(
                chatId = setup.firstChatId,
                messageId = target.id,
                userId = setup.userAId,
                reactionType = ChatMessageReactionType.HEART,
                now = base.plusSeconds(1).plusMinutes(5)
            )
        }.also { assertEquals(DomainErrorCode.CHAT_ABANDONED, it.code) }
        assertEquals(ChatStatus.ACTIVE, chatStatus(setup.firstChatId))
        assertEquals(0, chatEndedAuditCount(setup.firstChatId))
    }

    @Test
    fun `heart does not cancel a pending mutual completion request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        val partnerMessage = chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(ready.chatId).last()

        chatService.putMessageReaction(
            chatId = ready.chatId,
            messageId = partnerMessage.id,
            userId = ready.userAId,
            reactionType = ChatMessageReactionType.HEART,
            now = ready.startedAt.plusMinutes(10).plusSeconds(5)
        )

        assertEquals(SecondChatResolutionRequestStatus.PENDING, requestStatus(request.id))
        assertEquals(ready.userBId, chatRepository.findById(ready.chatId).orElseThrow().lastMessageSenderId)
    }

    // ---------------------------------------------------------------- Second Chat precedence (R03)

    @Test
    fun `terminal deadline before completion expiry cancels the request even when the completion lane runs first`() {
        // Automatic inactivity due at +19:00, completion expires at +19:30, processing at +19:35.
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(18).plusSeconds(30))
        assertEquals(ready.startedAt.plusMinutes(19).plusSeconds(30).toInstant(), request.expiresAt.toInstant())

        assertTrue(
            secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(
                request.id,
                ready.startedAt.plusMinutes(19).plusSeconds(35)
            )
        )

        val chat = chatRepository.findById(ready.chatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chat.endedReason)
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(request.id))
        assertEquals(1, reliabilityEventCount(ready.userAId, ready.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertEquals(0, reliabilityEventCount(ready.userBId, ready.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertEquals(1, chatEndedAuditCount(ready.chatId))

        // The other lanes now see a terminal chat: no second winner, no extra effects.
        assertFalse(secondChatConversationLifecycleService.processAutomaticInactivity(ready.chatId, ready.startedAt.plusMinutes(20)))
        assertFalse(secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(request.id, ready.startedAt.plusMinutes(20)))
        assertEquals(1, chatEndedAuditCount(ready.chatId))
    }

    @Test
    fun `terminal lane also cancels a completion request that was still live at the terminal deadline`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(18).plusSeconds(30))

        assertTrue(secondChatConversationLifecycleService.processAutomaticInactivity(ready.chatId, ready.startedAt.plusMinutes(19).plusSeconds(35)))

        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(request.id))
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(ready.chatId).orElseThrow().endedReason)
    }

    @Test
    fun `completion expiry before the terminal deadline is preserved as timed out`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(17))

        assertTrue(
            secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(
                request.id,
                ready.startedAt.plusMinutes(19).plusSeconds(5)
            )
        )

        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, requestStatus(request.id))
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(ready.chatId).orElseThrow().endedReason)
    }

    @Test
    fun `completion expiry at the same instant as the terminal deadline is timed out before the terminal outcome`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(18))
        assertEquals(ready.startedAt.plusMinutes(19).toInstant(), request.expiresAt.toInstant())

        assertTrue(secondChatConversationLifecycleService.processAutomaticInactivity(ready.chatId, ready.startedAt.plusMinutes(19).plusSeconds(10)))

        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, requestStatus(request.id))
        assertEquals(ChatStatus.ABANDONED, chatStatus(ready.chatId))
    }

    @Test
    fun `completion expiry alone stays non terminal when no terminal deadline is due`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        val homeA = homeVersion(ready.userAId)

        assertTrue(secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(request.id, request.expiresAt))

        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, requestStatus(request.id))
        assertEquals(ChatStatus.ACTIVE, chatStatus(ready.chatId))
        assertEquals(homeA + 1, homeVersion(ready.userAId))
    }

    @Test
    fun `new request after an earlier due terminal outcome cancels the live completion request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(18).plusSeconds(30))

        val result =
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = ready.connectionId,
                requesterUserId = ready.userBId,
                now = ready.startedAt.plusMinutes(19).plusSeconds(35)
            )

        assertFalse(result.created)
        assertNull(result.request)
        assertEquals(ChatStatus.ABANDONED, result.status.chatStatus)
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(request.id))
    }

    @Test
    fun `completion accept after an earlier due inactivity is rejected and cancels the request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(18).plusSeconds(30))

        val result =
            secondChatConversationLifecycleService.decideMutualCompletion(
                connectionId = ready.connectionId,
                requestId = request.id,
                responderUserId = ready.userBId,
                decision = CompletionDecision.ACCEPTED,
                now = ready.startedAt.plusMinutes(19).plusSeconds(5)
            )

        assertTrue(result is CompletionDecisionResult.Rejected)
        assertEquals(DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED, (result as CompletionDecisionResult.Rejected).code)
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(request.id))
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(ready.chatId).orElseThrow().endedReason)
        assertEquals(0, reliabilityEventCount(ready.userAId, ready.connectionId, UserReliabilityEventType.SECOND_CHAT_MUTUAL_COMPLETION))
    }

    @Test
    fun `completion accept before the deadline finishes the chat with the reused locked request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))

        val result =
            secondChatConversationLifecycleService.decideMutualCompletion(
                connectionId = ready.connectionId,
                requestId = request.id,
                responderUserId = ready.userBId,
                decision = CompletionDecision.ACCEPTED,
                now = request.expiresAt.minusNanos(1_000)
            )

        assertTrue(result is CompletionDecisionResult.Applied)
        assertEquals(SecondChatResolutionRequestStatus.ACCEPTED, requestStatus(request.id))
        val chat = chatRepository.findById(ready.chatId).orElseThrow()
        assertEquals(ChatStatus.FINISHED, chat.status)
        assertEquals(ChatEndReason.SECOND_CHAT_MUTUAL_COMPLETION, chat.endedReason)
    }

    @Test
    fun `expired claim loses to an earlier absolute timeout and applies no inactivity penalty`() {
        val claimFixture = claimReady()
        chatRepository.updateTimeoutAt(claimFixture.chatId, claimFixture.claimCreatedAt.plusSeconds(30))

        assertTrue(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(5)
            )
        )

        val chat = chatRepository.findById(claimFixture.chatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(claimFixture.claimId))
        assertEquals(0, reliabilityEventCount(claimFixture.userBId, claimFixture.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertNoConnectionLocks(claimFixture.userAId, claimFixture.userBId)
    }

    @Test
    fun `expired claim due before other deadlines wins once and repeated processing is a no-op`() {
        val claimFixture = claimReady()

        assertTrue(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(5)
            )
        )
        assertFalse(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(6)
            )
        )
        assertFalse(secondChatConversationLifecycleService.processAbsoluteTimeout(claimFixture.chatId, claimFixture.claimExpiresAt.plusMinutes(200)))

        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(claimFixture.chatId).orElseThrow().endedReason)
        assertEquals(SecondChatResolutionRequestStatus.COMPLETED, requestStatus(claimFixture.claimId))
        assertEquals(1, reliabilityEventCount(claimFixture.userBId, claimFixture.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertEquals(1, chatEndedAuditCount(claimFixture.chatId))
    }

    @Test
    fun `expired claim on a chat already ended by another path is cancelled without penalty`() {
        val claimFixture = claimReady()
        chatRepository.findById(claimFixture.chatId).orElseThrow().let {
            it.status = ChatStatus.CANCELLED
            it.endedReason = ChatEndReason.SAFETY_REPORT
            it.endedAt = claimFixture.claimCreatedAt.plusSeconds(10)
            chatRepository.saveAndFlush(it)
        }

        assertTrue(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(5)
            )
        )

        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(claimFixture.claimId))
        val chat = chatRepository.findById(claimFixture.chatId).orElseThrow()
        assertEquals(ChatStatus.CANCELLED, chat.status)
        assertEquals(ChatEndReason.SAFETY_REPORT, chat.endedReason)
        assertEquals(0, reliabilityEventCount(claimFixture.userBId, claimFixture.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertFalse(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(6)
            )
        )
    }

    @Test
    fun `expired claim without a reference message is cancelled and does not block later lifecycle processing`() {
        val claimFixture = claimReady()
        secondChatResolutionRequestRepository.findById(claimFixture.claimId).orElseThrow().let {
            it.referenceMessageId = null
            secondChatResolutionRequestRepository.saveAndFlush(it)
        }

        assertTrue(
            secondChatConversationLifecycleService.processExpiredPartnerInactivityClaim(
                claimFixture.claimId,
                claimFixture.claimExpiresAt.plusSeconds(5)
            )
        )

        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(claimFixture.claimId))
        assertEquals(ChatStatus.ACTIVE, chatStatus(claimFixture.chatId))
        assertEquals(0, reliabilityEventCount(claimFixture.userBId, claimFixture.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertTrue(secondChatResolutionRequestRepository.findExpiredPendingRequestIdsByType(
            now = claimFixture.claimExpiresAt.plusMinutes(1),
            type = com.reals.backend.domain.SecondChatResolutionRequestType.PARTNER_INACTIVITY,
            pageable = org.springframework.data.domain.PageRequest.of(0, 10)
        ).none { it == claimFixture.claimId })

        // The genuine automatic inactivity later still resolves normally.
        assertTrue(secondChatConversationLifecycleService.processAutomaticInactivity(claimFixture.chatId, claimFixture.lastMessageAt.plusMinutes(10)))
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(claimFixture.chatId).orElseThrow().endedReason)
    }

    @Test
    fun `second chat message immediately before automatic inactivity is accepted and resets the response clock`() {
        val ready = mutualCompletionReady()

        val result = send(ready.chatId, ready.userAId, "Aquí estoy", ready.startedAt.plusMinutes(19).minusNanos(1_000))

        assertTrue(result is ChatService.SendMessageResult.Sent)
        assertEquals(ChatStatus.ACTIVE, chatStatus(ready.chatId))
        assertEquals(ready.userAId, chatRepository.findById(ready.chatId).orElseThrow().lastMessageSenderId)
    }

    @Test
    fun `second chat message exactly at automatic inactivity commits the outcome and is rejected`() {
        val ready = mutualCompletionReady()

        val result = send(ready.chatId, ready.userAId, "Demasiado tarde", ready.startedAt.plusMinutes(19))

        assertRejected(result, DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED)
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(ready.chatId).orElseThrow().endedReason)
        assertEquals(2, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(ready.chatId).size)
    }

    @Test
    fun `second chat message at absolute timeout keeps the chat expired code and commits the neutral outcome`() {
        val ready = mutualCompletionReady()
        val timeoutAt = ready.startedAt.plusMinutes(12)
        chatRepository.updateTimeoutAt(ready.chatId, timeoutAt)

        assertTrue(send(ready.chatId, ready.userAId, "Antes", timeoutAt.minusNanos(1_000)) is ChatService.SendMessageResult.Sent)
        val result = send(ready.chatId, ready.userBId, "Después", timeoutAt)

        assertRejected(result, DomainErrorCode.CHAT_EXPIRED)
        val chat = chatRepository.findById(ready.chatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
        assertNoConnectionLocks(ready.userAId, ready.userBId)
    }

    @Test
    fun `message replay after a terminal outcome returns the committed message without mutation`() {
        val ready = mutualCompletionReady()
        val clientMessageId = UUID.randomUUID()
        val sent = sendMessageOrThrow(
            chatId = ready.chatId,
            senderId = ready.userAId,
            content = "Mensaje confirmado",
            clientMessageId = clientMessageId,
            now = ready.startedAt.plusMinutes(10)
        )
        assertTrue(secondChatConversationLifecycleService.processAutomaticInactivity(ready.chatId, ready.startedAt.plusMinutes(20)))

        val replay = sendMessageOrThrow(
            chatId = ready.chatId,
            senderId = ready.userAId,
            content = "Mensaje confirmado",
            clientMessageId = clientMessageId,
            now = ready.startedAt.plusMinutes(21)
        )

        assertEquals(sent.id, replay.id)
        assertEquals(3, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(ready.chatId).size)
        assertEquals(1, chatEndedAuditCount(ready.chatId))
    }

    // ---------------------------------------------------------------- fixtures and helpers

    private data class SecondFixture(
        val userAId: UUID,
        val userBId: UUID,
        val connectionId: UUID,
        val chatId: UUID,
        val startedAt: OffsetDateTime
    )

    private data class ClaimFixture(
        val userAId: UUID,
        val userBId: UUID,
        val connectionId: UUID,
        val chatId: UUID,
        val claimId: UUID,
        val lastMessageAt: OffsetDateTime,
        val claimCreatedAt: OffsetDateTime,
        val claimExpiresAt: OffsetDateTime
    )

    /** Both participants messaged; B sent last at +9min, so automatic inactivity is due at +19min. */
    // ---------------------------------------------------------------- First Chat exit (C03)

    @Test
    fun `first chat ordinary exit actions cannot override a due inactivity outcome`() {
        val setup = createMatchWithFirstChat("corrective-exit-inactivity")
        val start = pinFirstChatStart(setup.firstChatId)
        setClock(start.plusSeconds(10))
        val pending = chatExitService.requestMutualCancellation(setup.firstChatId, setup.userAId)
        // Inactivity (start + 5min) is due; the absolute timeout (start + 15min) is not.
        val inactivityDeadline = start.plusMinutes(5)
        setClock(inactivityDeadline)

        val actions: List<() -> Unit> = listOf(
            { chatExitService.requestMutualCancellation(setup.firstChatId, setup.userAId) },
            { chatExitService.acceptMutualCancellation(setup.firstChatId, pending.id, setup.userBId) },
            { chatExitService.rejectMutualCancellation(setup.firstChatId, pending.id, setup.userBId) },
            { chatExitService.timeoutMutualCancellation(setup.firstChatId, pending.id, setup.userAId) },
            { chatExitService.cancelChatUnilaterally(setup.firstChatId, setup.userAId) }
        )
        actions.forEach { action ->
            val error = assertThrows(DomainConflictException::class.java) { action() }
            assertEquals(DomainErrorCode.CHAT_ABANDONED, error.code)
        }

        // Side-effect free: nothing was cancelled, rewarded or penalized by the exit attempts.
        assertEquals(ChatStatus.ACTIVE, chatStatus(setup.firstChatId))
        assertEquals(ChatExitRequestStatus.PENDING, chatExitRequestRepository.findById(pending.id).orElseThrow().status)
        assertEquals(1, chatExitRequestRepository.findByChatIdOrderByCreatedAtDesc(setup.firstChatId).size)
        assertEquals(0, chatEndedAuditCount(setup.firstChatId))
        assertEquals(0, userReliabilityEventRepository.findAll().count { it.relatedChatId == setup.firstChatId })

        // A pending mutual cancellation does not pause inactivity: the canonical outcome applies.
        assertTrue(chatLifecycleService.processFirstChatDeadline(setup.firstChatId, inactivityDeadline))
        val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chat.endedReason)
        assertEquals(inactivityDeadline.toInstant(), chat.endedAt?.toInstant())
    }

    @Test
    fun `first chat exit before the inactivity deadline keeps unilateral cancellation semantics`() {
        val setup = createMatchWithFirstChat("corrective-exit-before-deadline")
        val start = pinFirstChatStart(setup.firstChatId)
        // Immediately before the inactivity deadline (start + 5min), by the service clock only.
        val now = start.plusMinutes(5).minusNanos(1_000)
        setClock(now)

        val outcome = chatExitService.cancelChatUnilaterally(setup.firstChatId, setup.userAId)

        assertEquals(ChatStatus.CANCELLED, outcome.chat.status)
        assertEquals(ChatEndReason.UNILATERAL_CANCEL, outcome.chat.endedReason)
        assertEquals(now.toInstant(), outcome.chat.endedAt?.toInstant())
        assertEquals(now.toInstant(), outcome.exitRequest.resolvedAt?.toInstant())
    }

    @Test
    fun `first chat safety cancellation stays available after inactivity is due`() {
        val setup = createMatchWithFirstChat("corrective-exit-safety")
        val start = pinFirstChatStart(setup.firstChatId)
        // Inactivity was due at start + 5min; the absolute timeout (start + 15min) is not.
        val now = start.plusMinutes(6)
        setClock(now)

        val outcome = chatExitService.cancelChatForSafety(
            chatId = setup.firstChatId,
            reporterUserId = setup.userAId,
            details = "Mensajes inapropiados"
        )

        assertEquals(ChatStatus.CANCELLED, outcome.chat.status)
        assertEquals(ChatEndReason.SAFETY_REPORT, outcome.chat.endedReason)
        assertEquals(now.toInstant(), outcome.chat.endedAt?.toInstant())
    }

    /**
     * Pins an active First Chat to a whole-second start with no message and the absolute timeout
     * at start + 15min, so inactivity is due at start + 5min. Returns the start.
     */
    private fun pinFirstChatStart(chatId: UUID): OffsetDateTime {
        val chat = chatRepository.findById(chatId).orElseThrow()
        val start = chat.startedAt.withNano(0)
        chat.startedAt = start
        chat.timeoutAt = start.plusMinutes(15)
        chat.lastMessageAt = null
        chatRepository.saveAndFlush(chat)
        return start
    }

    private fun setClock(now: OffsetDateTime) = controlledInstant.set(now.toInstant())

    private fun mutualCompletionReady(): SecondFixture {
        val setup = createActiveSecondChat()
        val startedAt = chatRepository.findById(setup.secondChatId).orElseThrow().conversationStartedAt!!
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "Mensaje A", startedAt.plusMinutes(1))
        sendMessageOrThrow(setup.secondChatId, setup.userBId, "Mensaje B", startedAt.plusMinutes(9))
        return SecondFixture(setup.userAId, setup.userBId, setup.connectionId, setup.secondChatId, startedAt)
    }

    /** A sent the only message at +1min and claimed B's inactivity at +6min (expires at +7min). */
    private fun claimReady(): ClaimFixture {
        val setup = createActiveSecondChat()
        val startedAt = chatRepository.findById(setup.secondChatId).orElseThrow().conversationStartedAt!!
        val lastMessageAt = startedAt.plusMinutes(1)
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "¿Seguimos?", lastMessageAt)
        val claimCreatedAt = startedAt.plusMinutes(6)
        val claim =
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = setup.connectionId,
                requesterUserId = setup.userAId,
                now = claimCreatedAt
            ).also { assertTrue(it.created) }.request!!
        return ClaimFixture(
            userAId = setup.userAId,
            userBId = setup.userBId,
            connectionId = setup.connectionId,
            chatId = setup.secondChatId,
            claimId = claim.id,
            lastMessageAt = lastMessageAt,
            claimCreatedAt = claimCreatedAt,
            claimExpiresAt = claim.expiresAt
        )
    }

    private fun requestCompletion(
        fixture: SecondFixture,
        requesterUserId: UUID,
        now: OffsetDateTime
    ) = secondChatConversationLifecycleService.createMutualCompletionRequest(
        connectionId = fixture.connectionId,
        requesterUserId = requesterUserId,
        now = now
    ).also { assertTrue(it.created) }.request!!

    private fun send(
        chatId: UUID,
        senderId: UUID,
        content: String,
        now: OffsetDateTime
    ): ChatService.SendMessageResult =
        chatService.sendMessageWithResult(chatId = chatId, senderId = senderId, content = content, now = now)

    private fun assertRejected(result: ChatService.SendMessageResult, code: DomainErrorCode) {
        assertTrue(result is ChatService.SendMessageResult.RejectedAfterResolution, result.toString())
        assertEquals(code, (result as ChatService.SendMessageResult.RejectedAfterResolution).code)
    }

    private fun startedAt(chatId: UUID): OffsetDateTime =
        chatRepository.findById(chatId).orElseThrow().startedAt

    private fun chatStatus(chatId: UUID): ChatStatus =
        chatRepository.findById(chatId).orElseThrow().status

    private fun requestStatus(requestId: UUID): SecondChatResolutionRequestStatus =
        secondChatResolutionRequestRepository.findById(requestId).orElseThrow().status

    private fun homeVersion(userId: UUID): Long =
        homeStatusRepository.findById(userId).map { it.version }.orElse(0L)

    private fun chatEndedAuditCount(chatId: UUID): Int =
        auditEventRepository.findAll().count {
            it.eventType == AuditEventType.CHAT_ENDED &&
                it.aggregateType == AuditAggregateType.CHAT &&
                it.aggregateId == chatId
        }

    private fun firstChatReliabilityEventCount(chatId: UUID): Int =
        userReliabilityEventRepository.findAll().count {
            it.relatedChatId == chatId && it.eventType == UserReliabilityEventType.FIRST_CHAT_EXPIRED_NO_DECISION
        }

    private fun reliabilityEventCount(
        userId: UUID,
        connectionId: UUID,
        type: UserReliabilityEventType
    ): Int =
        userReliabilityEventRepository.findAll().count {
            it.userId == userId && it.relatedConnectionId == connectionId && it.eventType == type
        }
}
