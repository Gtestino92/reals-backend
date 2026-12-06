package com.reals.backend.service

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class LifecycleTransitionMetricsTest {

    private val registry = SimpleMeterRegistry()
    private val deadline = OffsetDateTime.parse("2026-12-06T12:00:00Z")
    private val clock = MutableClock(deadline.toInstant())
    private val metrics = MicrometerLifecycleTransitionMetrics(registry, clock)

    @AfterEach
    fun clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization()
        }
    }

    @Test
    fun `records lag between deadline and observation clock with bounded tags`() {
        clock.set(deadline.plusSeconds(7))

        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_ABSOLUTE_TIMEOUT,
            trigger = LifecycleTransitionTrigger.SCHEDULER,
            deadline = deadline
        )

        val timer = timer("second_chat_absolute_timeout", "scheduler")
        assertEquals(1, timer.count())
        assertEquals(7_000.0, timer.totalTime(TimeUnit.MILLISECONDS))
        assertEquals(setOf("transition", "trigger"), timer.id.tags.map { it.key }.toSet())
    }

    @Test
    fun `lag is measured when the transaction commits, not when the transition was decided`() {
        TransactionSynchronizationManager.initSynchronization()
        // Decision taken 2s after the deadline...
        clock.set(deadline.plusSeconds(2))
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_MUTUAL_COMPLETION_TIMEOUT,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline
        )
        assertNull(registry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timer())

        // ...but the commit only completes 5s after the deadline.
        clock.set(deadline.plusSeconds(5))
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit)

        val timer = timer("second_chat_mutual_completion_timeout", "request")
        assertEquals(1, timer.count())
        assertEquals(5_000.0, timer.totalTime(TimeUnit.MILLISECONDS))
    }

    @Test
    fun `commit at or before the deadline records zero lag`() {
        clock.set(deadline.minusSeconds(3))
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.FIRST_CHAT_INACTIVITY,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline
        )
        clock.set(deadline)
        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.FIRST_CHAT_INACTIVITY,
            trigger = LifecycleTransitionTrigger.REQUEST,
            deadline = deadline
        )

        val timer = timer("first_chat_inactivity", "request")
        assertEquals(2, timer.count())
        assertEquals(0.0, timer.totalTime(TimeUnit.NANOSECONDS))
    }

    @Test
    fun `rolled back transition is never observed`() {
        TransactionSynchronizationManager.initSynchronization()

        metrics.recordDeadlineTransition(
            transition = LifecycleDeadlineTransition.SECOND_CHAT_INITIAL_SILENCE,
            trigger = LifecycleTransitionTrigger.SCHEDULER,
            deadline = deadline
        )
        TransactionSynchronizationManager.getSynchronizations().forEach {
            it.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK)
        }

        assertNull(registry.find(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG).timer())
    }

    @Test
    fun `series cardinality is bounded by the closed transition and trigger enums`() {
        clock.set(deadline.plusSeconds(1))
        repeat(3) {
            LifecycleDeadlineTransition.entries.forEach { transition ->
                LifecycleTransitionTrigger.entries.forEach { trigger ->
                    metrics.recordDeadlineTransition(transition, trigger, deadline)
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

    private fun timer(transition: String, trigger: String) =
        registry.get(MicrometerLifecycleTransitionMetrics.DEADLINE_LAG)
            .tag("transition", transition)
            .tag("trigger", trigger)
            .timer()

    private class MutableClock(private var current: Instant) : Clock() {
        fun set(value: OffsetDateTime) {
            current = value.toInstant()
        }

        override fun instant(): Instant = current

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }
}
