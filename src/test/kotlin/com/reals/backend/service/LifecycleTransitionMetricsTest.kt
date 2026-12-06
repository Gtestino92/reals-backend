package com.reals.backend.service

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

class LifecycleTransitionMetricsTest {

    private val registry = SimpleMeterRegistry()
    private val metrics = MicrometerLifecycleTransitionMetrics(registry)
    private val deadline = OffsetDateTime.parse("2026-12-06T12:00:00Z")

    @AfterEach
    fun clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `records lag between deadline and decision with bounded tags`() {
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_ABSOLUTE_TIMEOUT,
            trigger = LifecycleTransitionTrigger.SCHEDULER,
            deadline = deadline,
            decidedAt = deadline.plusSeconds(7)
        )

        val timer = registry.get(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG)
            .tag("transition", "second_chat_absolute_timeout")
            .tag("trigger", "scheduler")
            .timer()
        assertEquals(1, timer.count())
        assertEquals(7_000.0, timer.totalTime(TimeUnit.MILLISECONDS))
        assertEquals(setOf("transition", "trigger"), timer.id.tags.map { it.key }.toSet())
    }

    @Test
    fun `decision before or at the deadline records zero lag`() {
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.FIRST_CHAT_INACTIVITY,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline,
            decidedAt = deadline.minusSeconds(3)
        )
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.FIRST_CHAT_INACTIVITY,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline,
            decidedAt = deadline
        )

        val timer = registry.get(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG)
            .tag("transition", "first_chat_inactivity")
            .tag("trigger", "request")
            .timer()
        assertEquals(2, timer.count())
        assertEquals(0.0, timer.totalTime(TimeUnit.NANOSECONDS))
    }

    @Test
    fun `observation inside a transaction is published only after commit`() {
        TransactionSynchronizationManager.initSynchronization()

        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_MUTUAL_COMPLETION_TIMEOUT,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline,
            decidedAt = deadline.plusNanos(1_000_000)
        )
        assertNull(registry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timer())

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit)

        assertEquals(1, registry.get(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timer().count())
    }

    @Test
    fun `rolled back transition is never observed`() {
        TransactionSynchronizationManager.initSynchronization()

        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_INITIAL_SILENCE,
            trigger = LifecycleTransitionTrigger.SCHEDULER,
            deadline = deadline,
            decidedAt = deadline.plusSeconds(1)
        )
        TransactionSynchronizationManager.getSynchronizations().forEach {
            it.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)
        }

        assertNull(registry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timer())
    }

    @Test
    fun `series cardinality is bounded by the closed transition and trigger enums`() {
        repeat(3) {
            LifecycleDeadlineTransition.entries.forEach { transition ->
                LifecycleTransitionTrigger.entries.forEach { trigger ->
                    metrics.recordDeadlineTransition(transition, trigger, deadline, deadline.plusSeconds(1))
                }
            }
        }

        val timers = registry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timers()
        assertEquals(LifecycleDeadlineTransition.entries.size * LifecycleTransitionTrigger.entries.size, timers.size)
        assertTrue(timers.all { timer -> timer.id.tags.map { it.key }.toSet() == setOf("transition", "trigger") })
        assertTrue(
            LifecycleDeadlineTransition.entries.all { it.tagValue.matches(Regex("[a-z_]+")) },
            "tag values must be static snake_case identifiers"
        )
    }
}
