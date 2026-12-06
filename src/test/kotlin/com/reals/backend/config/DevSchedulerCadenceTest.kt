package com.reals.backend.config

import com.reals.backend.scheduler.*
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import org.springframework.mock.env.MockEnvironment
import org.springframework.scheduling.annotation.Scheduled
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DevSchedulerCadenceTest {
    @Test
    fun `dev defaults resolve to supported cadences and retain environment overrides`() {
        val environment = profileEnvironment("dev")

        val jobs = listOf(
            ScheduledEntry(MatchmakingJob::class.java, "run", "MATCHMAKING", 15_000L),
            ScheduledEntry(SchedulingActivationJob::class.java, "run", "SCHEDULING_ACTIVATION", 15_000L),
            ScheduledEntry(ChatTimeoutJob::class.java, "run", "CHAT_TIMEOUT", 15_000L),
            ScheduledEntry(InactivityCheckJob::class.java, "run", "INACTIVITY_CHECK", 15_000L),
            ScheduledEntry(SecondChatLifecycleJob::class.java, "run", "SECOND_CHAT_LIFECYCLE", 30_000L),
            ScheduledEntry(SecondChatLifecycleJob::class.java, "runDeadlines", "SECOND_CHAT_DEADLINE", 10_000L),
            ScheduledEntry(SecondChatStartNotificationJob::class.java, "run", "SECOND_CHAT_START_NOTIFICATION", 60_000L),
            ScheduledEntry(VisualPhaseExpirationJob::class.java, "run", "VISUAL_PHASE_EXPIRATION", 60_000L),
            ScheduledEntry(SchedulingNegotiationTimeoutJob::class.java, "run", "SCHEDULING_TIMEOUT", 60_000L),
            ScheduledEntry(PenaltyExpirationJob::class.java, "run", "PENALTY_EXPIRATION", 60_000L)
        )
        for (job in jobs) {
            assertCadence(environment, job)
        }

        val notificationWindowMinutes =
            environment.getRequiredProperty("notifications.second-chat-start.latest-send-after-start-minutes").toLong()
        assertTrue(Duration.ofMinutes(notificationWindowMinutes) > Duration.ofSeconds(60))

        val activationLock = SchedulingActivationJob::class.java.getMethod("run")
            .getAnnotation(SchedulerLock::class.java).lockAtLeastFor
        assertEquals("PT30S", MockEnvironment().resolveRequiredPlaceholders(activationLock))
    }

    @Test
    fun `prod user-visible deadline jobs use short cadences with consistent minimum locks`() {
        val environment = profileEnvironment("prod")

        val jobs = listOf(
            ScheduledEntry(ChatTimeoutJob::class.java, "run", "CHAT_TIMEOUT", 15_000L),
            ScheduledEntry(InactivityCheckJob::class.java, "run", "INACTIVITY_CHECK", 15_000L),
            ScheduledEntry(SecondChatLifecycleJob::class.java, "runDeadlines", "SECOND_CHAT_DEADLINE", 10_000L),
            ScheduledEntry(SecondChatLifecycleJob::class.java, "run", "SECOND_CHAT_LIFECYCLE", 120_000L)
        )
        for (job in jobs) {
            assertCadence(environment, job)
        }
    }

    @Test
    fun `second chat lanes use distinct ShedLock names and fallback minimum locks`() {
        val deadlineLock = SecondChatLifecycleJob::class.java.getMethod("runDeadlines")
            .getAnnotation(SchedulerLock::class.java)
        val retentionLock = SecondChatLifecycleJob::class.java.getMethod("run")
            .getAnnotation(SchedulerLock::class.java)

        assertEquals(SecondChatLifecycleJob.DEADLINE_JOB_NAME, deadlineLock.name)
        assertEquals(SecondChatLifecycleJob.RETENTION_JOB_NAME, retentionLock.name)
        assertTrue(deadlineLock.name != retentionLock.name)

        val noProfile = MockEnvironment()
        assertEquals("PT5S", noProfile.resolveRequiredPlaceholders(deadlineLock.lockAtLeastFor))
        assertEquals(
            "PT30S",
            noProfile.resolveRequiredPlaceholders(
                ChatTimeoutJob::class.java.getMethod("run").getAnnotation(SchedulerLock::class.java).lockAtLeastFor
            )
        )
        assertEquals(
            "PT15S",
            noProfile.resolveRequiredPlaceholders(
                InactivityCheckJob::class.java.getMethod("run").getAnnotation(SchedulerLock::class.java).lockAtLeastFor
            )
        )
    }

    private data class ScheduledEntry(
        val type: Class<*>,
        val method: String,
        val variableStem: String,
        val expectedMs: Long
    )

    private fun profileEnvironment(profile: String): MockEnvironment {
        val environment = MockEnvironment()
        YamlPropertySourceLoader().load(profile, ClassPathResource("application-$profile.yml"))
            .forEach { environment.propertySources.addLast(it) }
        return environment
    }

    private fun assertCadence(
        environment: MockEnvironment,
        job: ScheduledEntry
    ) {
        val label = "${job.type.simpleName}.${job.method}"
        val run = job.type.getMethod(job.method)
        val delay = run.getAnnotation(Scheduled::class.java).fixedDelayString
        val lock = run.getAnnotation(SchedulerLock::class.java)
        val lockMinimum = Duration.parse(environment.resolveRequiredPlaceholders(lock.lockAtLeastFor)).toMillis()
        assertEquals(job.expectedMs, environment.resolveRequiredPlaceholders(delay).toLong(), label)
        assertTrue(lockMinimum <= job.expectedMs, label)
        environment.setProperty("SCHEDULER_${job.variableStem}_JOB_FIXED_DELAY", "120000")
        assertEquals(120_000L, environment.resolveRequiredPlaceholders(delay).toLong(), label)
    }
}
