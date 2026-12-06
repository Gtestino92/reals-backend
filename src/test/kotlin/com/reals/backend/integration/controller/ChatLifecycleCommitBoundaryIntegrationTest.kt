package com.reals.backend.integration.controller

import com.reals.backend.domain.AuditAggregateType
import com.reals.backend.domain.AuditEventType
import com.reals.backend.domain.ChatEndReason
import com.reals.backend.domain.ChatStatus
import com.reals.backend.domain.MatchState
import com.reals.backend.domain.SecondChatResolutionRequestStatus
import com.reals.backend.domain.UserReliabilityEventType
import com.reals.backend.integration.ControllerIT
import com.reals.backend.service.ChatService
import com.reals.backend.service.LifecycleDeadlineTransition
import com.reals.backend.service.LifecycleTransitionTrigger
import com.reals.backend.service.MicrometerLifecycleTransitionMetrics
import com.reals.backend.service.exception.DomainConflictException
import com.reals.backend.service.exception.DomainErrorCode
import io.micrometer.core.instrument.MeterRegistry
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Real transaction-boundary coverage for request-triggered lifecycle outcomes (R01, R06).
 * Fixtures are committed through [TransactionTemplate], the endpoint runs outside any
 * rollback-managed test transaction, and persisted state is read back in a new transaction.
 * HTTP requests use the authoritative backend clock, so fixtures place deadlines in the past.
 */
@TestPropertySource(properties = ["user-reliability.enabled=true"])
class ChatLifecycleCommitBoundaryIntegrationTest : ControllerIT() {

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var meterRegistry: MeterRegistry

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `text post after expired second chat absolute deadline commits the timeout then returns conflict`() {
        val setup = tx {
            createActiveSecondChat().also {
                chatRepository.updateTimeoutAt(it.secondChatId, OffsetDateTime.now().minusSeconds(1))
            }
        }
        val homeA = tx { homeVersion(setup.userAId) }
        val homeB = tx { homeVersion(setup.userBId) }

        postText(setup.secondChatId, setup.userAId, "¿Hola?")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_EXPIRED.name)))

        tx {
            val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
            assertEquals(ChatStatus.EXPIRED, chat.status)
            assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
            assertTrue(chat.readOnlyUntil != null)
            assertEquals(0, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.secondChatId).size)
            assertEquals(1, chatEndedAuditCount(setup.secondChatId))
            assertNoConnectionLocks(setup.userAId, setup.userBId)
            assertEquals(homeA + 1, homeVersion(setup.userAId))
            assertEquals(homeB + 1, homeVersion(setup.userBId))
        }

        // The committed terminal state answers the retry; nothing is applied twice.
        postText(setup.secondChatId, setup.userAId, "¿Hola?")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_EXPIRED.name)))
        tx { assertEquals(1, chatEndedAuditCount(setup.secondChatId)) }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `audio post after expired second chat absolute deadline commits the timeout without uploading`() {
        val setup = tx {
            createActiveSecondChat().also {
                chatRepository.updateTimeoutAt(it.secondChatId, OffsetDateTime.now().minusSeconds(1))
            }
        }

        postAudio(setup.secondChatId, setup.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_EXPIRED.name)))

        tx {
            val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
            assertEquals(ChatStatus.EXPIRED, chat.status)
            assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
            assertEquals(0, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.secondChatId).size)
            assertEquals(1, chatEndedAuditCount(setup.secondChatId))
            assertNoConnectionLocks(setup.userAId, setup.userBId)
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `text post after due second chat automatic inactivity commits the abandonment and penalty once`() {
        val setup = tx {
            createActiveSecondChat().also {
                val now = OffsetDateTime.now()
                chatRepository.findById(it.secondChatId).orElseThrow().let { chat ->
                    chat.conversationStartedAt = now.minusMinutes(15)
                    chatRepository.saveAndFlush(chat)
                }
                sendMessageOrThrow(it.secondChatId, it.userAId, "¿Sigues ahí?", now.minusMinutes(11))
            }
        }

        postText(setup.secondChatId, setup.userBId, "Perdón, volví")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.SECOND_CHAT_CONVERSATION_ALREADY_RESOLVED.name)))

        tx {
            val chat = chatRepository.findById(setup.secondChatId).orElseThrow()
            assertEquals(ChatStatus.ABANDONED, chat.status)
            assertEquals(ChatEndReason.SECOND_CHAT_PARTNER_INACTIVITY, chat.endedReason)
            assertEquals(1, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.secondChatId).size)
            assertEquals(1, abandonedAfterJoinCount(setup.userBId, setup.connectionId))
            assertEquals(0, abandonedAfterJoinCount(setup.userAId, setup.connectionId))
            assertNoConnectionLocks(setup.userAId, setup.userBId)
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `text post after expired first chat absolute deadline commits the expiry then returns conflict`() {
        val setup = tx {
            createMatchWithFirstChat("commit-first-expired").also {
                chatRepository.updateTimeoutAt(it.firstChatId, OffsetDateTime.now().minusSeconds(1))
            }
        }

        postText(setup.firstChatId, setup.userAId, "Hola")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_EXPIRED.name)))

        tx {
            val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
            assertEquals(ChatStatus.EXPIRED, chat.status)
            assertEquals(ChatEndReason.ABSOLUTE_TIMEOUT, chat.endedReason)
            assertEquals(MatchState.EXPIRED, matchRepository.findById(setup.matchId).orElseThrow().state)
            assertEquals(1, chatEndedAuditCount(setup.firstChatId))
            assertEquals(2, firstChatExpiredReliabilityCount(setup.firstChatId))
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `text and audio posts after due first chat inactivity commit the abandonment then return conflict`() {
        val text = tx { firstChatWithDueInactivity("commit-first-inactive-text") }
        postText(text.firstChatId, text.userAId, "Hola")
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_ABANDONED.name)))

        val audio = tx { firstChatWithDueInactivity("commit-first-inactive-audio") }
        postAudio(audio.firstChatId, audio.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_ABANDONED.name)))

        tx {
            listOf(text.firstChatId, audio.firstChatId).forEach { chatId ->
                val chat = chatRepository.findById(chatId).orElseThrow()
                assertEquals(ChatStatus.ABANDONED, chat.status)
                assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chat.endedReason)
                assertEquals(0, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(chatId).size)
                assertEquals(1, chatEndedAuditCount(chatId))
            }
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `committed message replay after the deadline returns the original message without resolving lifecycle`() {
        val setup = tx { createMatchWithFirstChat("commit-replay") }
        val clientMessageId = UUID.randomUUID()
        postText(setup.firstChatId, setup.userAId, "Mensaje original", clientMessageId)
            .andExpect(status().isOk)
        val originalId = tx {
            chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.firstChatId).single().id
        }
        tx { chatRepository.updateTimeoutAt(setup.firstChatId, OffsetDateTime.now().minusSeconds(1)) }

        postText(setup.firstChatId, setup.userAId, "Mensaje original", clientMessageId)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id", equalTo(originalId.toString())))
        tx {
            assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.firstChatId).orElseThrow().status)
            assertEquals(1, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.firstChatId).size)
        }

        postText(setup.firstChatId, setup.userAId, "Mensaje nuevo", UUID.randomUUID())
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_EXPIRED.name)))
        tx {
            assertEquals(ChatStatus.EXPIRED, chatRepository.findById(setup.firstChatId).orElseThrow().status)
            assertEquals(1, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.firstChatId).size)
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `heart at a due first chat inactivity deadline is rejected without persisting a transition`() {
        val setup = tx {
            createMatchWithFirstChat("commit-heart").let { fixture ->
                val now = OffsetDateTime.now()
                chatRepository.findById(fixture.firstChatId).orElseThrow().let {
                    it.startedAt = now.minusMinutes(6)
                    chatRepository.saveAndFlush(it)
                }
                val target = sendMessageOrThrow(fixture.firstChatId, fixture.userBId, "¿Café o té?", now.minusMinutes(5).minusSeconds(30))
                fixture to target.id
            }
        }
        val (fixture, targetId) = setup

        mockMvc.perform(
            put("/api/chats/${fixture.firstChatId}/messages/$targetId/reaction")
                .with(authenticatedAs(fixture.userAId))
                .contentType(jsonContentType)
                .content("""{"type":"HEART"}""")
        )
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.CHAT_ABANDONED.name)))

        tx {
            assertEquals(ChatStatus.ACTIVE, chatRepository.findById(fixture.firstChatId).orElseThrow().status)
            assertEquals(null, chatMessageRepository.findById(targetId).orElseThrow().reactionType)
            assertEquals(0, chatEndedAuditCount(fixture.firstChatId))
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `concurrent scheduler and message admission at a due deadline produce exactly one terminal winner`() {
        repeat(4) { iteration ->
            val setup = tx { firstChatWithDueInactivity("commit-race-$iteration") }
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val scheduler = executor.submit(Callable {
                    start.await()
                    runCatching { chatLifecycleService.processFirstChatDeadline(setup.firstChatId) }
                })
                val message = executor.submit(Callable {
                    start.await()
                    runCatching { chatService.sendMessageWithResult(setup.firstChatId, setup.userAId, "Carrera") }
                })
                start.countDown()
                val schedulerOutcome = scheduler.get(20, TimeUnit.SECONDS)
                val messageOutcome = message.get(20, TimeUnit.SECONDS)

                val schedulerApplied = schedulerOutcome.getOrThrow()
                val messageApplied = messageOutcome.getOrNull() is ChatService.SendMessageResult.RejectedAfterResolution
                if (messageOutcome.isFailure) {
                    val error = messageOutcome.exceptionOrNull()
                    assertTrue(error is DomainConflictException, error.toString())
                    assertEquals(DomainErrorCode.CHAT_ABANDONED, (error as DomainConflictException).code)
                } else {
                    assertEquals(DomainErrorCode.CHAT_ABANDONED, (messageOutcome.getOrThrow() as ChatService.SendMessageResult.RejectedAfterResolution).code)
                }
                assertTrue(schedulerApplied xor messageApplied, "scheduler=$schedulerApplied message=$messageApplied")
            } finally {
                executor.shutdownNow()
            }

            tx {
                val chat = chatRepository.findById(setup.firstChatId).orElseThrow()
                assertEquals(ChatStatus.ABANDONED, chat.status)
                assertEquals(ChatEndReason.INACTIVITY_TIMEOUT, chat.endedReason)
                assertEquals(0, chatMessageRepository.findByChatSessionIdOrderBySentAtAsc(setup.firstChatId).size)
                assertEquals(1, chatEndedAuditCount(setup.firstChatId))
                assertEquals(2, firstChatExpiredReliabilityCount(setup.firstChatId))
            }
        }
    }

    // ------------------------------------------------- C02: settlement survives a rejected action

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `completion retry during requester cooldown commits the expired request timeout then returns conflict`() {
        val setup = tx { completionFixture(latestSender = Sender.B) }
        val request = tx { expiredCompletionRequest(setup, requester = setup.userAId) }
        val homeA = tx { homeVersion(setup.userAId) }
        val homeB = tx { homeVersion(setup.userBId) }
        val timeouts = completionTimeoutMetricCount()

        postCompletionRequest(setup.connectionId, setup.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN.name)))

        // Compared with the persisted (microsecond) expiresAt.
        val expectedCooldownEnd = tx {
            secondChatResolutionRequestRepository.findById(request.id).orElseThrow().expiresAt.plusSeconds(60).toInstant()
        }
        tx {
            val persisted = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
            assertEquals(SecondChatResolutionRequestStatus.TIMED_OUT, persisted.status)
            assertTrue(!persisted.resolvedAt!!.isBefore(persisted.expiresAt))
            assertEquals(1, secondChatResolutionRequestRepository.findAll().count { it.connectionId == setup.connectionId })
            assertEquals(ChatStatus.ACTIVE, chatRepository.findById(setup.secondChatId).orElseThrow().status)
            assertEquals(homeA + 1, homeVersion(setup.userAId))
            assertEquals(homeB + 1, homeVersion(setup.userBId))
            // Delayed processing does not move the cooldown: it stays anchored to expiresAt.
            assertEquals(expectedCooldownEnd, cooldownUntil(setup, setup.userAId)?.toInstant())
        }
        assertEquals(timeouts + 1, completionTimeoutMetricCount())

        // Replay: nothing left to settle, the same conflict is returned without new side effects.
        postCompletionRequest(setup.connectionId, setup.userAId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.SECOND_CHAT_COMPLETION_REQUEST_COOLDOWN.name)))
        tx {
            assertEquals(homeA + 1, homeVersion(setup.userAId))
            assertEquals(expectedCooldownEnd, cooldownUntil(setup, setup.userAId)?.toInstant())
        }
        assertEquals(timeouts + 1, completionTimeoutMetricCount())
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `rejected inactivity claim still commits the timeout of an expired completion request`() {
        // A sent the latest message, so B cannot claim A's inactivity.
        val setup = tx { completionFixture(latestSender = Sender.A) }
        val request = tx { expiredCompletionRequest(setup, requester = setup.userAId) }

        postInactivityClaim(setup.connectionId, setup.userBId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.SECOND_CHAT_INACTIVITY_CLAIM_NOT_AVAILABLE.name)))

        tx {
            assertEquals(
                SecondChatResolutionRequestStatus.TIMED_OUT,
                secondChatResolutionRequestRepository.findById(request.id).orElseThrow().status
            )
            assertEquals(1, secondChatResolutionRequestRepository.findAll().count { it.connectionId == setup.connectionId })
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    fun `rejected action does not settle a live completion request`() {
        val setup = tx { completionFixture(latestSender = Sender.A) }
        val request = tx {
            secondChatConversationLifecycleService.createMutualCompletionRequest(
                connectionId = setup.connectionId,
                requesterUserId = setup.userAId,
                now = OffsetDateTime.now().minusSeconds(5)
            ).request!!
        }
        val homeA = tx { homeVersion(setup.userAId) }

        postInactivityClaim(setup.connectionId, setup.userBId)
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.code", equalTo(DomainErrorCode.SECOND_CHAT_INACTIVITY_CLAIM_NOT_AVAILABLE.name)))
        postCompletionRequest(setup.connectionId, setup.userAId)
            .andExpect(status().isOk)

        tx {
            val persisted = secondChatResolutionRequestRepository.findById(request.id).orElseThrow()
            assertEquals(SecondChatResolutionRequestStatus.PENDING, persisted.status)
            assertEquals(null, persisted.resolvedAt)
            assertEquals(homeA, homeVersion(setup.userAId))
        }
    }

    private enum class Sender { A, B }

    /** Active Second Chat, conversation started 15 minutes ago, both participants messaged. */
    private fun completionFixture(latestSender: Sender): ActiveSecondChatFixture =
        createActiveSecondChat().also {
            val now = OffsetDateTime.now()
            chatRepository.findById(it.secondChatId).orElseThrow().let { chat ->
                chat.conversationStartedAt = now.minusMinutes(15)
                chatRepository.saveAndFlush(chat)
            }
            val (first, latest) = if (latestSender == Sender.A) it.userBId to it.userAId else it.userAId to it.userBId
            sendMessageOrThrow(it.secondChatId, first, "Hola", now.minusMinutes(9))
            sendMessageOrThrow(it.secondChatId, latest, "¿Cómo va?", now.minusMinutes(3))
        }

    /** Pending completion request whose `expiresAt` already passed on the backend clock. */
    private fun expiredCompletionRequest(setup: ActiveSecondChatFixture, requester: UUID) =
        secondChatConversationLifecycleService.createMutualCompletionRequest(
            connectionId = setup.connectionId,
            requesterUserId = requester,
            now = OffsetDateTime.now().minusSeconds(61)
        ).request!!.also { assertTrue(it.expiresAt.isBefore(OffsetDateTime.now())) }

    private fun cooldownUntil(setup: ActiveSecondChatFixture, userId: UUID): OffsetDateTime? =
        secondChatConversationLifecycleService.buildStatus(
            connection = connectionRepository.findById(setup.connectionId).orElseThrow(),
            chat = chatRepository.findById(setup.secondChatId).orElseThrow(),
            userId = userId,
            now = OffsetDateTime.now()
        ).mutualCompletionCooldownUntil

    private fun completionTimeoutMetricCount(): Long =
        meterRegistry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG)
            .tag("transition", LifecycleDeadlineTransition.SECOND_CHAT_MUTUAL_COMPLETION_TIMEOUT.tagValue)
            .tag("trigger", LifecycleTransitionTrigger.REQUEST.tagValue)
            .timer()?.count() ?: 0L

    private fun postCompletionRequest(connectionId: UUID, userId: UUID) = mockMvc.perform(
        post("/api/connections/$connectionId/second-chat/completion-requests")
            .with(authenticatedAs(userId))
    )

    private fun postInactivityClaim(connectionId: UUID, userId: UUID) = mockMvc.perform(
        post("/api/connections/$connectionId/second-chat/inactivity-claims")
            .with(authenticatedAs(userId))
    )

    private fun <T> tx(block: () -> T): T =
        TransactionTemplate(transactionManager).execute { block() } as T

    /** First chat without messages whose inactivity deadline (startedAt + 5min) passed 1 minute ago. */
    private fun firstChatWithDueInactivity(prefix: String): MatchFixture =
        createMatchWithFirstChat(prefix).also { fixture ->
            chatRepository.findById(fixture.firstChatId).orElseThrow().let {
                it.startedAt = OffsetDateTime.now().minusMinutes(6)
                chatRepository.saveAndFlush(it)
            }
        }

    private fun postText(
        chatId: UUID,
        userId: UUID,
        content: String,
        clientMessageId: UUID? = null
    ) = mockMvc.perform(
        post("/api/chats/$chatId/messages")
            .with(authenticatedAs(userId))
            .contentType(jsonContentType)
            .content(
                objectMapper.writeValueAsString(
                    buildMap {
                        put("content", content)
                        clientMessageId?.let { put("clientMessageId", it.toString()) }
                    }
                )
            )
    )

    private fun postAudio(chatId: UUID, userId: UUID) = mockMvc.perform(
        multipart("/api/chats/$chatId/audio-messages")
            .file(MockMultipartFile("file", "message.m4a", "audio/mp4", validAudioBytes()))
            .file(
                MockMultipartFile(
                    "clientMessageId",
                    "",
                    "text/plain",
                    UUID.randomUUID().toString().toByteArray(Charsets.UTF_8)
                )
            )
            .with(authenticatedAs(userId))
    )

    private fun validAudioBytes(): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/fixtures/audio/valid-aac-short.m4a")) {
            "Missing audio fixture"
        }.use { it.readBytes() }

    private fun homeVersion(userId: UUID): Long =
        homeStatusRepository.findById(userId).map { it.version }.orElse(0L)

    private fun chatEndedAuditCount(chatId: UUID): Int =
        auditEventRepository.findAll().count {
            it.eventType == AuditEventType.CHAT_ENDED &&
                it.aggregateType == AuditAggregateType.CHAT &&
                it.aggregateId == chatId
        }

    private fun firstChatExpiredReliabilityCount(chatId: UUID): Int =
        userReliabilityEventRepository.findAll().count {
            it.relatedChatId == chatId && it.eventType == UserReliabilityEventType.FIRST_CHAT_EXPIRED_NO_DECISION
        }

    private fun abandonedAfterJoinCount(userId: UUID, connectionId: UUID): Int =
        userReliabilityEventRepository.findAll().count {
            it.userId == userId &&
                it.relatedConnectionId == connectionId &&
                it.eventType == UserReliabilityEventType.SECOND_CHAT_ABANDONED_AFTER_JOIN
        }
}
