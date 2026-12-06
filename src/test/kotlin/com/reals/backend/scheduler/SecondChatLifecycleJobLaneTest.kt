package com.reals.backend.scheduler

import com.reals.backend.domain.ConnectionState
import com.reals.backend.domain.NegotiationStatus
import com.reals.backend.repository.ScheduleNegotiationRepository
import com.reals.backend.service.ChatLifecycleService
import com.reals.backend.service.LifecycleTransitionTrigger
import com.reals.backend.service.SecondChatConversationLifecycleService
import com.reals.backend.service.SecondChatLifecycleService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.data.domain.Pageable
import java.time.OffsetDateTime
import java.util.UUID

class SecondChatLifecycleJobLaneTest {

    private val chatLifecycleService = Mockito.mock(ChatLifecycleService::class.java)
    private val secondChatLifecycleService = Mockito.mock(SecondChatLifecycleService::class.java)
    private val conversationLifecycleService = Mockito.mock(SecondChatConversationLifecycleService::class.java)
    private val negotiationRepository = Mockito.mock(ScheduleNegotiationRepository::class.java)
    private val metrics = RecordingSchedulerMetrics()

    @Test
    fun `deadline lane processes one bounded batch per deadline type and never touches retention candidates`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val backlog = UUID.randomUUID()
        Mockito.`when`(conversationLifecycleService.findTimedOutActiveChatIds(anyOffsetDateTime(), eqValue(3)))
            .thenReturn(listOf(first, second, backlog))
        Mockito.`when`(conversationLifecycleService.findExpiredMutualCompletionRequestIds(anyOffsetDateTime(), eqValue(3)))
            .thenReturn(listOf(first))
        Mockito.`when`(
            conversationLifecycleService.processAbsoluteTimeout(eqValue(first), anyOffsetDateTime(), eqValue(LifecycleTransitionTrigger.SCHEDULER))
        ).thenReturn(true)
        Mockito.`when`(
            conversationLifecycleService.processAbsoluteTimeout(eqValue(second), anyOffsetDateTime(), eqValue(LifecycleTransitionTrigger.SCHEDULER))
        ).thenReturn(false)
        Mockito.`when`(conversationLifecycleService.processExpiredMutualCompletionRequest(eqValue(first), anyOffsetDateTime()))
            .thenReturn(true)

        val summary = job(batchSize = 2).processSecondChatDeadlines()

        assertEquals(3, summary.processed)
        assertEquals(2, summary.succeeded)
        assertEquals(1, summary.skipped)
        assertEquals(0, summary.failed)
        assertEquals(listOf(SecondChatLifecycleJob.DEADLINE_JOB_NAME), metrics.jobNames)
        assertEquals(listOf<Boolean?>(true), metrics.backlogRemaining)
        Mockito.verify(conversationLifecycleService, Mockito.never())
            .processAbsoluteTimeout(eqValue(backlog), anyOffsetDateTime(), eqValue(LifecycleTransitionTrigger.SCHEDULER))
        Mockito.verify(secondChatLifecycleService).findExpiredPendingNoShowClaimIds(anyOffsetDateTime(), eqValue(3))
        Mockito.verify(secondChatLifecycleService).findHardCutoffNoShowConnectionIds(anyOffsetDateTime(), eqValue(3))
        Mockito.verify(conversationLifecycleService).findExpiredPartnerInactivityClaimIds(anyOffsetDateTime(), eqValue(3))
        Mockito.verify(conversationLifecycleService).findInitialSilenceDueChatIds(anyOffsetDateTime(), eqValue(3))
        Mockito.verify(conversationLifecycleService).findAutomaticInactivityDueChatIds(anyOffsetDateTime(), eqValue(3))
        Mockito.verifyNoInteractions(chatLifecycleService, negotiationRepository)
    }

    @Test
    fun `deadline lane isolates a failing candidate and still processes later candidates`() {
        val failing = UUID.randomUUID()
        val next = UUID.randomUUID()
        Mockito.`when`(conversationLifecycleService.findInitialSilenceDueChatIds(anyOffsetDateTime(), eqValue(101)))
            .thenReturn(listOf(failing, next))
        Mockito.`when`(conversationLifecycleService.processInitialSilence(eqValue(failing), anyOffsetDateTime()))
            .thenThrow(IllegalStateException("simulated rollback"))
        Mockito.`when`(conversationLifecycleService.processInitialSilence(eqValue(next), anyOffsetDateTime()))
            .thenReturn(true)

        val summary = job(batchSize = 100).processSecondChatDeadlines()

        assertEquals(2, summary.processed)
        assertEquals(1, summary.succeeded)
        assertEquals(1, summary.failed)
        assertEquals(listOf<Boolean?>(false), metrics.backlogRemaining)
        Mockito.verify(conversationLifecycleService).processInitialSilence(eqValue(next), anyOffsetDateTime())
    }

    @Test
    fun `empty deadline lane run records a zero summary without backlog`() {
        val summary = job(batchSize = 100).processSecondChatDeadlines()

        assertEquals(0, summary.processed)
        assertEquals(0, summary.failed)
        assertEquals(listOf(SecondChatLifecycleJob.DEADLINE_JOB_NAME), metrics.jobNames)
        assertEquals(listOf<Boolean?>(false), metrics.backlogRemaining)
    }

    @Test
    fun `retention lane only processes retention candidates under its own job name`() {
        val readOnly = UUID.randomUUID()
        Mockito.`when`(chatLifecycleService.findExpiredReadOnlySecondChatIds(anyOffsetDateTime(), eqValue(2)))
            .thenReturn(listOf(readOnly))
        Mockito.`when`(chatLifecycleService.closeExpiredReadOnlySecondChat(eqValue(readOnly))).thenReturn(true)

        val summary = job(batchSize = 1).processSecondChatRetention()

        assertEquals(1, summary.processed)
        assertEquals(1, summary.succeeded)
        assertEquals(listOf(SecondChatLifecycleJob.RETENTION_JOB_NAME), metrics.jobNames)
        assertEquals(listOf<Boolean?>(false), metrics.backlogRemaining)
        Mockito.verify(negotiationRepository)
            .findExpiredConfirmedScheduledNegotiationConnectionIdsWithoutSecondChat(
                eqValue(NegotiationStatus.CONFIRMED),
                eqValue(ConnectionState.SECOND_CHAT_SCHEDULED),
                anyOffsetDateTime(),
                anyPageable()
            )
        Mockito.verify(chatLifecycleService).findTimedOutAvailableSecondChatIds(anyOffsetDateTime(), eqValue(2))
        Mockito.verifyNoInteractions(secondChatLifecycleService, conversationLifecycleService)
    }

    @Test
    fun `dev run executes deadline lane before retention lane`() {
        job(batchSize = 100).runNowForDev()

        assertEquals(
            listOf(SecondChatLifecycleJob.DEADLINE_JOB_NAME, SecondChatLifecycleJob.RETENTION_JOB_NAME),
            metrics.jobNames
        )
    }

    private fun job(batchSize: Int): SecondChatLifecycleJob =
        SecondChatLifecycleJob(
            chatLifecycleService = chatLifecycleService,
            secondChatLifecycleService = secondChatLifecycleService,
            secondChatConversationLifecycleService = conversationLifecycleService,
            negotiationRepository = negotiationRepository,
            batchSize = batchSize,
            schedulerMetrics = metrics
        )

    private fun anyOffsetDateTime(): OffsetDateTime {
        Mockito.any(OffsetDateTime::class.java)
        return OffsetDateTime.now()
    }

    private fun anyPageable(): Pageable {
        Mockito.any(Pageable::class.java)
        return Pageable.ofSize(1)
    }

    private fun <T> eqValue(value: T): T {
        Mockito.eq(value)
        return value
    }

    private class RecordingSchedulerMetrics : SchedulerMetrics {
        val jobNames = mutableListOf<String>()
        val backlogRemaining = mutableListOf<Boolean?>()

        override fun recordJobRun(
            jobName: String,
            summary: JobRunSummary,
            startedAt: Long,
            backlogRemaining: Boolean?
        ) {
            jobNames += jobName
            this.backlogRemaining += backlogRemaining
        }
    }
}
