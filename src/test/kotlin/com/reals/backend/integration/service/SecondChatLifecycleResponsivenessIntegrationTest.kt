package com.reals.backend.integration.service

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatMessageReactionType
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.ConnectionState
import com.reals.backend.domain.SecondChatResolutionRequestStatus
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.integration.BaseIT
import com.reals.backend.service.ChatService
import com.reals.backend.service.SecondChatConversationLifecycleService
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.security.access.AccessDeniedException
import org.springframework.test.context.TestPropertySource
import java.time.OffsetDateTime
import java.util.UUID

/**
 * B1 regression coverage for second-chat deadline semantics: expired mutual-completion
 * requests are non-terminal and non-blocking, terminal outcomes follow the earliest due
 * deadline, and the absolute timeout carries the same side effects as every other terminal
 * conversation outcome. All clocks are explicit; no test sleeps.
 */
@TestPropertySource(properties = ["user-reliability.enabled=true"])
class SecondChatLifecycleResponsivenessIntegrationTest : BaseIT() {

    @Test
    fun `expired mutual completion stops blocking at expiresAt and requester cooldown is measured from expiresAt`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        val expiresAt = request.expiresAt
        val homeA = homeVersion(ready.userAId)
        val homeB = homeVersion(ready.userBId)

        val partnerBefore = status(ready, ready.userBId, expiresAt.minusNanos(1))
        assertEquals(request.id, partnerBefore.activeResolutionRequest?.id)
        assertFalse(partnerBefore.canRequestMutualCompletion)

        val partnerAtExpiry = status(ready, ready.userBId, expiresAt)
        assertEquals(request.id, partnerAtExpiry.activeResolutionRequest?.id)
        assertTrue(partnerAtExpiry.canRequestMutualCompletion)
        assertNull(partnerAtExpiry.mutualCompletionCooldownUntil)

        val requesterAtExpiry = status(ready, ready.userAId, expiresAt)
        assertFalse(requesterAtExpiry.canRequestMutualCompletion)
        assertSameInstant(expiresAt.plusSeconds(60), requesterAtExpiry.mutualCompletionCooldownUntil)
        assertFalse(status(ready, ready.userAId, expiresAt.plusSeconds(60).minusNanos(1)).canRequestMutualCompletion)
        val requesterAfterCooldown = status(ready, ready.userAId, expiresAt.plusSeconds(60))
        assertTrue(requesterAfterCooldown.canRequestMutualCompletion)
        assertNull(requesterAfterCooldown.mutualCompletionCooldownUntil)

        // Status reads are side-effect free: nothing was persisted and no Home was invalidated.
        assertEquals(SecondChatResolutionRequestStatus.PENDING, requestStatus(request.id))
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(ready.chatId).orElseThrow().status)
        assertEquals(homeA, homeVersion(ready.userAId))
        assertEquals(homeB, homeVersion(ready.userBId))

        // A delayed scheduler persists the timeout 45s late; the cooldown still ends at expiresAt + 60s.
        assertTrue(secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(request.id, expiresAt.plusSeconds(45)))
        val persisted = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, persisted.status)
        assertSameInstant(expiresAt.plusSeconds(45), persisted.resolvedAt)
        assertSameInstant(
            expiresAt.plusSeconds(60),
            status(ready, ready.userAId, expiresAt.plusSeconds(50)).mutualCompletionCooldownUntil
        )
        assertFalse(secondChatConversationLifecycleService.processExpiredMutualCompletionRequest(request.id, expiresAt.plusSeconds(46)))

        assertThrows(DomainConflictException::class.java) {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = ready.connectionId,
                requesterUserId = ready.userAId,
                now = expiresAt.plusSeconds(60).minusNanos(1)
            )
        }.also { assertEquals(DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN, it.code) }
        val next = requestCompletion(ready, ready.userAId, expiresAt.plusSeconds(60))
        assertEquals(SecondChatResolutionRequestStatus.PENDING, next.status)
    }

    @Test
    fun `message at exact mutual completion expiry keeps conversation writable and times out request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        val expiresAt = request.expiresAt
        val clientMessageId = UUID.randomUUID()

        val sent = sendMessageOrThrow(
            chatId = ready.chatId,
            senderId = ready.userBId,
            content = "Sigo aquí, ¿seguimos?",
            clientMessageId = clientMessageId,
            now = expiresAt
        )

        val chat = chatRepository.findById(ready.chatId).orElseThrow()
        assertEquals(ChatStatus.ACTIVE, chat.status)
        assertEquals(ready.userBId, chat.lastMessageSenderId)
        val timedOut = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, timedOut.status)
        assertSameInstant(expiresAt, timedOut.resolvedAt)
        assertSameInstant(
            expiresAt.plusSeconds(60),
            status(ready, ready.userAId, expiresAt.plusSeconds(1)).mutualCompletionCooldownUntil
        )

        val messageCount = chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(ready.chatId).size
        val replay = sendMessageOrThrow(
            chatId = ready.chatId,
            senderId = ready.userBId,
            content = "Sigo aquí, ¿seguimos?",
            clientMessageId = clientMessageId,
            now = expiresAt.plusSeconds(2)
        )
        assertEquals(sent.id, replay.id)
        assertEquals(messageCount, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(ready.chatId).size)

        val reacted = chatService.putMessageReaction(
            chatId = ready.chatId,
            messageId = sent.id,
            userId = ready.userAId,
            reactionType = ChatMessageReactionType.HEART,
            now = expiresAt.plusSeconds(3)
        )
        assertEquals(ChatMessageReactionType.HEART, reacted.reactionType)
        assertEquals(0, completionEventCount(ready.connectionId))
    }

    @Test
    fun `message immediately before mutual completion expiry cancels the request`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        // One microsecond: the smallest step the persisted timestamp columns represent exactly.
        val sentAt = request.expiresAt.minusNanos(1_000)

        sendMessageOrThrow(ready.chatId, ready.userBId, "Todavía no", sentAt)

        val cancelled = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, cancelled.status)
        assertSameInstant(sentAt, cancelled.resolvedAt)
        assertSameInstant(
            sentAt.plusSeconds(60),
            status(ready, ready.userAId, sentAt.plusSeconds(1)).mutualCompletionCooldownUntil
        )
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(ready.chatId).orElseThrow().status)
    }

    @Test
    fun `inactivity claim at expired mutual completion times out the request before creating the claim`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        // B sent the latest message at +9min, so B may claim from +14min; the request expired at +11min.
        val claimAt = ready.startedAt.plusMinutes(14)

        val claim =
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = ready.connectionId,
                requesterUserId = ready.userBId,
                now = claimAt
            )

        assertTrue(claim.created)
        assertEquals(SecondChatResolutionRequestStatus.PENDING, claim.request?.status)
        val timedOut = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
        assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, timedOut.status)
        assertSameInstant(claimAt, timedOut.resolvedAt)
    }

    @Test
    fun `invalid expired inactivity claim is cancelled and does not reject the message`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        val partnerMessage = sendMessageOrThrow(setup.secondChatId, setup.userBId, "Hola", startedAt.plusMinutes(1))
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "¿Estás?", startedAt.plusMinutes(2))
        val claim =
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = setup.connectionId,
                requesterUserId = setup.userAId,
                now = startedAt.plusMinutes(7)
            ).request!!
        // Corrupt the claim so its reference no longer belongs to the requester.
        secondChatResolutionRequestRepository.findById(claim.id).orElseThrow().let {
            it.referenceMessageId = partnerMessage.id
            secondChatResolutionRequestRepository.saveAndFlush(it)
        }

        val result = chatService.sendMessageWithResult(
            chatId = setup.secondChatId,
            senderId = setup.userBId,
            content = "Perdón, aquí estoy",
            now = claim.expiresAt
        )

        assertTrue(result is ChatService.SendMessageResult.Sent)
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.secondChatId).orElseThrow().status)
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(claim.id))
        assertEquals(0, reliabilityEventCount(setup.userBId, setup.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
    }

    @Test
    fun `status at expired inactivity claim stops requiring a response and disables actions without mutating`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "¿Seguimos?", startedAt.plusMinutes(1))
        val claim =
            secondChatConversationLifecycleService.createPartnerInactivityClaim(
                connectionId = setup.connectionId,
                requesterUserId = setup.userAId,
                now = startedAt.plusMinutes(6)
            ).request!!
        val fixture = Fixture(setup.userAId, setup.userBId, setup.connectionId, setup.secondChatId, startedAt)

        assertTrue(status(fixture, setup.userBId, claim.expiresAt.minusNanos(1)).mustRespondToPartner)
        assertFalse(status(fixture, setup.userBId, claim.expiresAt).mustRespondToPartner)
        val requesterAtExpiry = status(fixture, setup.userAId, claim.expiresAt)
        assertFalse(requesterAtExpiry.canClaimPartnerInactivity)
        assertFalse(requesterAtExpiry.canRequestMutualCompletion)
        assertEquals(SecondChatResolutionRequestStatus.PENDING, requestStatus(claim.id))
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.secondChatId).orElseThrow().status)
    }

    @Test
    fun `absolute timeout due before automatic inactivity ends neutrally even when processed late`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "Último mensaje", startedAt.plusMinutes(1))
        chatRepository.updateTimeoutAt(setup.secondChatId, startedAt.plusMinutes(5))

        assertTrue(secondChatConversationLifecycleService.processAutomaticInactivity(setup.secondChatId, startedAt.plusMinutes(11)))

        val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
        assertEquals(0, reliabilityEventCount(setup.userBId, setup.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
        assertNoConnectionLocks(setup.userAId, setup.userBId)
    }

    @Test
    fun `absolute timeout due before initial silence ends neutrally without penalties`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        chatRepository.updateTimeoutAt(setup.secondChatId, startedAt.plusMinutes(5))

        assertTrue(secondChatConversationLifecycleService.processInitialSilence(setup.secondChatId, startedAt.plusMinutes(10)))

        val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
        listOf(setup.userAId, setup.userBId).forEach {
            assertEquals(0, reliabilityEventCount(it, setup.connectionId, UserReliabilityEventType.SECOND_CHAT_NO_CONVERSATION_STARTED))
        }
    }

    @Test
    fun `automatic inactivity due before absolute timeout wins when the timeout candidate is processed`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "Último mensaje", startedAt.plusMinutes(1))
        chatRepository.updateTimeoutAt(setup.secondChatId, startedAt.plusMinutes(20))

        assertTrue(secondChatConversationLifecycleService.processAbsoluteTimeout(setup.secondChatId, startedAt.plusMinutes(20)))

        val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
        assertEquals(ChatStatus.ABANDONED, chat.status)
        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chat.endedReason)
        assertEquals(1, reliabilityEventCount(setup.userBId, setup.connectionId, UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN))
    }

    @Test
    fun `conversation outcome precedes absolute timeout when both deadlines are equal`() {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        val last = sendMessageOrThrow(setup.secondChatId, setup.userAId, "Último mensaje", startedAt.plusMinutes(1))
        val sharedDeadline = last.sentAt.plusMinutes(10)
        chatRepository.updateTimeoutAt(setup.secondChatId, sharedDeadline)

        assertFalse(secondChatConversationLifecycleService.processAbsoluteTimeout(setup.secondChatId, sharedDeadline.minusNanos(1)))
        assertTrue(secondChatConversationLifecycleService.processAbsoluteTimeout(setup.secondChatId, sharedDeadline))

        assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chatRepository.findById(setup.secondChatId).orElseThrow().endedReason)
    }

    @Test
    fun `absolute timeout settles pending completion audits releases capacity and invalidates both homes once`() {
        val ready = mutualCompletionReady()
        val request = requestCompletion(ready, ready.userAId, ready.startedAt.plusMinutes(10))
        val timeoutAt = ready.startedAt.plusMinutes(10).plusSeconds(30)
        chatRepository.updateTimeoutAt(ready.chatId, timeoutAt)

        assertFalse(secondChatConversationLifecycleService.processAbsoluteTimeout(ready.chatId, timeoutAt.minusNanos(1)))
        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(ready.chatId).orElseThrow().status)
        val homeA = homeVersion(ready.userAId)
        val homeB = homeVersion(ready.userBId)

        assertTrue(secondChatConversationLifecycleService.processAbsoluteTimeout(ready.chatId, timeoutAt))

        val chat = chatRepository.findById(ready.chatId).orElseThrow()
        assertEquals(ChatStatus.EXPIRED, chat.status)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
        assertSameInstant(timeoutAt, chat.endedAt)
        assertTrue(chat.readOnlyUntil!!.isAfter(timeoutAt))
        assertEquals(SecondChatResolutionRequestStatus.CANCELLED, requestStatus(request.id))
        assertEquals(1, chatEndedAuditCount(ready.chatId))
        assertNoConnectionLocks(ready.userAId, ready.userBId)
        assertEquals(homeA + 1, homeVersion(ready.userAId))
        assertEquals(homeB + 1, homeVersion(ready.userBId))
        assertEquals(ConnectionState.SECOND_CHAT, connectionRepository.findById(ready.connectionId).orElseThrow().state)
        assertEquals(0, completionEventCount(ready.connectionId))

        // Replay (duplicate scheduler run or another instance) is a no-op.
        assertFalse(secondChatConversationLifecycleService.processAbsoluteTimeout(ready.chatId, timeoutAt.plusMinutes(1)))
        assertEquals(1, chatEndedAuditCount(ready.chatId))
        assertEquals(homeA + 1, homeVersion(ready.userAId))
        assertEquals(homeB + 1, homeVersion(ready.userBId))
    }

    @Test
    fun `completion request at absolute timeout commits the timeout and returns the terminal status`() {
        val ready = mutualCompletionReady()
        val timeoutAt = ready.startedAt.plusMinutes(10).plusSeconds(30)
        chatRepository.updateTimeoutAt(ready.chatId, timeoutAt)

        val result =
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = ready.connectionId,
                requesterUserId = ready.userAId,
                now = timeoutAt
            )

        assertFalse(result.created)
        assertNull(result.request)
        assertEquals(ChatStatus.EXPIRED, result.status.chatStatus)
        assertFalse(result.status.canRequestMutualCompletion)
        assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chatRepository.findById(ready.chatId).orElseThrow().endedReason)
        assertEquals(1, chatEndedAuditCount(ready.chatId))

        assertThrows(DomainConflictException::class.java) {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = ready.connectionId,
                requesterUserId = ready.userAId,
                now = timeoutAt.plusSeconds(1)
            )
        }.also { assertEquals(DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED, it.code) }
        assertEquals(1, chatEndedAuditCount(ready.chatId))
    }

    @Test
    fun `non participant cannot trigger a due transition through a conversation action`() {
        val ready = mutualCompletionReady()
        val timeoutAt = ready.startedAt.plusMinutes(10).plusSeconds(30)
        chatRepository.updateTimeoutAt(ready.chatId, timeoutAt)

        assertThrows(AccessDeniedException::class.java) {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = ready.connectionId,
                requesterUserId = UUID.randomUUID(),
                now = timeoutAt
            )
        }

        assertEquals(ChatStatus.ACTIVE, chatRepository.findById(ready.chatId).orElseThrow().status)
        assertEquals(0, chatEndedAuditCount(ready.chatId))
    }

    private data class Fixture(
        val userAId: UUID,
        val userBId: UUID,
        val connectionId: UUID,
        val chatId: UUID,
        val startedAt: OffsetDateTime
    )

    /** Both participants messaged; B sent last at +9min, so automatic inactivity is due at +19min. */
    private fun mutualCompletionReady(): Fixture {
        val setup = createActiveSecondChat()
        val startedAt = conversationStartedAt(setup.secondChatId)
        sendMessageOrThrow(setup.secondChatId, setup.userAId, "Mensaje A", startedAt.plusMinutes(1))
        sendMessageOrThrow(setup.secondChatId, setup.userBId, "Mensaje B", startedAt.plusMinutes(9))
        return Fixture(setup.userAId, setup.userBId, setup.connectionId, setup.secondChatId, startedAt)
    }

    private fun requestCompletion(
        fixture: Fixture,
        requesterUserId: UUID,
        now: OffsetDateTime
    ) = secondChatConversationLifecycleService.createMutualCompletionRequest(
        connectionId = fixture.connectionId,
        requesterUserId = requesterUserId,
        now = now
    ).also { assertTrue(it.created) }.request!!

    private fun status(
        fixture: Fixture,
        userId: UUID,
        now: OffsetDateTime
    ): SecondChatConversationLifecycleService.SecondChatConversationStatus =
        secondChatConversationLifecycleService.buildStatus(
            connection = connectionRepository.findById(fixture.connectionId).orElseThrow(),
            chat = chatRepository.findById(fixture.chatId).orElseThrow(),
            userId = userId,
            now = now
        )

    private fun conversationStartedAt(chatId: UUID): OffsetDateTime =
        chatRepository.findById(chatId).orElseThrow().conversationStartedAt!!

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

    private fun completionEventCount(connectionId: UUID): Int =
        userReliabilityEventRepository.findAll().count {
            it.relatedConnectionId == connectionId &&
                it.eventType == UserReliabilityEventType.SECOND_CHAT_MUTUAL_COMPLETION
        }

    private fun reliabilityEventCount(
        userId: UUID,
        connectionId: UUID,
        type: UserReliabilityEventType
    ): Int =
        userReliabilityEventRepository.findAll().count {
            it.userId == userId && it.relatedConnectionId == connectionId && it.eventType == type
        }

    private fun assertSameInstant(expected: OffsetDateTime, actual: OffsetDateTime?) {
        assertEquals(expected.toInstant(), actual?.toInstant())
    }
}
