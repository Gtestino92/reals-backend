package com.reals.backend.integration.postgres

import com.reals.backend.config.ShedLockConfig
import com.reals.backend.domain.ChatStatus
import com.reals.backend.scheduler.AccountDeletionFinalizationJob
import com.reals.backend.scheduler.AccountProvisioningCleanupJob
import com.reals.backend.scheduler.ChatTimeoutJob
import com.reals.backend.scheduler.InactivityCheckJob
import com.reals.backend.scheduler.MatchExpirationJob
import com.reals.backend.scheduler.MatchmakingAvailabilityNotificationJob
import com.reals.backend.scheduler.MatchmakingJob
import com.reals.backend.scheduler.MediaCleanupJob
import com.reals.backend.scheduler.PenaltyExpirationJob
import com.reals.backend.scheduler.SchedulingActivationJob
import com.reals.backend.scheduler.SchedulingNegotiationTimeoutJob
import com.reals.backend.scheduler.SecondChatLifecycleJob
import com.reals.backend.scheduler.SecondChatReminderNotificationJob
import com.reals.backend.scheduler.SecondChatStartNotificationJob
import com.reals.backend.scheduler.UserReliabilityEventCleanupJob
import com.reals.backend.scheduler.VisualPhaseExpirationJob
import com.reals.backend.scheduler.VisualReviewReminderNotificationJob
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import javax.sql.DataSource
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor
import net.javacrumbs.shedlock.core.LockConfiguration
import net.javacrumbs.shedlock.core.LockProvider
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.AopProxyUtils
import org.springframework.aop.support.AopUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

/**
 * Scheduler idle overhead and ShedLock behavior on PostgreSQL 16.
 *
 * Jobs run through the real `@SchedulerLock` proxy with the production lock provider factory.
 * "Before" figures use ShedLock's default `JdbcTemplateLockProvider(dataSource, "shedlock")` and,
 * for the second-chat lanes, the job without a discovery transaction manager (one transaction per
 * candidate query), so both shapes are measured against the same database and fixture.
 */
@Import(JdbcStatementRecorder.Config::class, SchedulerStatementBudgetPostgresIT.LockConfig::class)
@TestPropertySource(properties = [
    "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.reals.backend.integration.postgres.SnapshotSqlInspector"
])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SchedulerStatementBudgetPostgresIT : PostgresITBase() {

    @TestConfiguration(proxyBeanMethods = false)
    @EnableSchedulerLock(defaultLockAtMostFor = "PT30S")
    class LockConfig {
        @Bean
        fun lockProvider(dataSource: DataSource): LockProvider = ShedLockConfig.shedLockProvider(dataSource)
    }

    @Autowired private lateinit var context: ApplicationContext
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var manager: PlatformTransactionManager

    private data class JobCall(val bean: Any, val method: String, val invoke: () -> Unit) {
        val lockName: String =
            AopUtils.getTargetClass(bean).getMethod(method).getAnnotation(SchedulerLock::class.java).name
    }

    private data class Cost(val statements: Int, val transactions: Int, val lockStatements: Int, val sql: List<String>) {
        val server get() = statements + 2 * transactions
        val bodyStatements get() = statements - lockStatements
    }

    @BeforeEach
    fun clearLocks() {
        jdbcTemplate.update("delete from shedlock")
    }

    private fun releaseLock(name: String) =
        jdbcTemplate.update("update shedlock set lock_until = timestamp '2000-01-01 00:00:00' where name = ?", name)

    private fun holdLockElsewhere(name: String) =
        jdbcTemplate.update("update shedlock set lock_until = timestamp '2999-01-01 00:00:00' where name = ?", name)

    private fun cost(block: () -> Unit): Cost {
        val (_, recording) = JdbcStatementRecorder.record(block)
        return Cost(
            statements = recording.statementCount,
            transactions = recording.serverTransactions,
            lockStatements = recording.count { it.contains("shedlock", ignoreCase = true) },
            sql = recording.statements.toList()
        )
    }

    private fun jobCalls(): List<JobCall> {
        fun <T : Any> bean(type: Class<T>): T? = context.getBeanProvider(type).ifAvailable
        val calls = mutableListOf<JobCall>()
        bean(SecondChatLifecycleJob::class.java)?.let {
            calls += JobCall(it, "runDeadlines") { it.runDeadlines() }
            calls += JobCall(it, "run") { it.run() }
        }
        bean(ChatTimeoutJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(InactivityCheckJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(MatchmakingJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(SchedulingActivationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(SecondChatReminderNotificationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(SecondChatStartNotificationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(VisualPhaseExpirationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(SchedulingNegotiationTimeoutJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(PenaltyExpirationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(MatchExpirationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(MatchmakingAvailabilityNotificationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(MediaCleanupJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(VisualReviewReminderNotificationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(AccountDeletionFinalizationJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(AccountProvisioningCleanupJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        bean(UserReliabilityEventCleanupJob::class.java)?.let { calls += JobCall(it, "run") { it.run() } }
        return calls
    }

    private fun lockConfiguration(name: String, atLeast: Duration = Duration.ZERO) =
        LockConfiguration(Instant.now(), name, Duration.ofMinutes(5), atLeast)

    @Test
    fun idleSchedulerStatementBudgets() {
        // ShedLock lock/unlock cost for the default and the production provider, steady state.
        val providers = mapOf(
            "default JdbcTemplateLockProvider" to JdbcTemplateLockProvider(dataSource, "shedlock"),
            "production autocommit provider" to ShedLockConfig.shedLockProvider(dataSource)
        )
        val lockCosts = providers.mapValues { (label, provider) ->
            val name = "B2Measure-$label"
            provider.lock(lockConfiguration(name)).orElseThrow().unlock() // creates the record and caches it
            val acquired = cost { provider.lock(lockConfiguration(name)).orElseThrow().unlock() }
            provider.lock(lockConfiguration(name, Duration.ofMinutes(1))).orElseThrow().unlock()
            val missed = cost { assertTrue(provider.lock(lockConfiguration(name)).isEmpty) }
            println("B2-LOCK | $label | acquired statements=${acquired.statements} tx=${acquired.transactions} " +
                "server=${acquired.server} | missed statements=${missed.statements} tx=${missed.transactions} server=${missed.server}")
            acquired to missed
        }
        assertEquals(2 to 2, lockCosts.getValue("default JdbcTemplateLockProvider").first.let { it.statements to it.transactions })
        assertEquals(1 to 1, lockCosts.getValue("default JdbcTemplateLockProvider").second.let { it.statements to it.transactions })
        assertEquals(2 to 0, lockCosts.getValue("production autocommit provider").first.let { it.statements to it.transactions })
        assertEquals(1 to 0, lockCosts.getValue("production autocommit provider").second.let { it.statements to it.transactions })

        // Before: each job body run unproxied under ShedLock's default provider; the second-chat lanes
        // use the job without a discovery transaction manager, i.e. the previous code path.
        val perQuery = SecondChatLifecycleJob(
            chatLifecycleService = chatLifecycleService,
            secondChatLifecycleService = secondChatLifecycleService,
            secondChatConversationLifecycleService = secondChatConversationLifecycleService,
            negotiationRepository = negotiationRepository,
            batchSize = 100
        )
        val defaultExecutor = DefaultLockingTaskExecutor(JdbcTemplateLockProvider(dataSource, "shedlock"))
        fun before(call: JobCall): Cost {
            val body: () -> Unit = when (call.lockName) {
                SecondChatLifecycleJob.DEADLINE_JOB_NAME -> { -> perQuery.runDeadlines() }
                SecondChatLifecycleJob.RETENTION_JOB_NAME -> { -> perQuery.run() }
                else -> {
                    val target = AopProxyUtils.getSingletonTarget(call.bean) ?: call.bean
                    val method = target.javaClass.getMethod(call.method);
                    { -> method.invoke(target) }
                }
            }
            val name = "B2Before-${call.lockName}"
            val run = { defaultExecutor.executeWithLock(Runnable { body() }, lockConfiguration(name)) }
            run()
            releaseLock(name)
            return cost(run).also { releaseLock(name) }
        }

        // After: every scheduled job through its real @SchedulerLock proxy with no eligible work.
        println("B2-JOB | job | before statements | before tx | before server | after statements | after tx | after server | held-elsewhere server")
        val idle = jobCalls().associate { call ->
            val beforeRun = before(call)
            releaseLock(call.lockName)
            call.invoke() // warm-up: creates the lock record and caches it in the provider
            releaseLock(call.lockName)
            val run = cost(call.invoke)
            holdLockElsewhere(call.lockName)
            val held = cost(call.invoke)
            println("B2-JOB | ${call.lockName} | ${beforeRun.statements} | ${beforeRun.transactions} | ${beforeRun.server} | " +
                "${run.statements} | ${run.transactions} | ${run.server} | ${held.server}")
            run.sql.forEach { println("B2-JOB-SQL | ${call.lockName} | $it") }
            assertEquals(2, beforeRun.lockStatements)
            assertEquals(2, run.lockStatements, "${call.lockName} acquires and releases with one statement each")
            assertEquals(beforeRun.bodyStatements, run.bodyStatements, "${call.lockName} runs the same candidate queries")
            assertEquals(1 to 0, held.statements to held.transactions, "${call.lockName} skips its body when the lock is held")
            call.lockName to run
        }
        assertEquals(17, idle.size, "all scheduled jobs except the scheduler-disabled AccountProvisioningCleanupJob")
        // Idle runs only read, except the retention cleanup whose idle run is its bounded delete.
        idle.filterKeys { it != "UserReliabilityEventCleanupJob" }.forEach { (name, run) ->
            assertTrue(run.sql.filterNot { it.contains("shedlock", ignoreCase = true) }
                .all { it.startsWith("select", ignoreCase = true) || it.startsWith("with", ignoreCase = true) },
                "$name idle run only reads")
        }
        val deadline = idle.getValue(SecondChatLifecycleJob.DEADLINE_JOB_NAME)
        val retention = idle.getValue(SecondChatLifecycleJob.RETENTION_JOB_NAME)
        assertEquals(7 to 1, deadline.bodyStatements to deadline.transactions, "one discovery transaction per lane")
        assertEquals(3 to 1, retention.bodyStatements to retention.transactions, "one discovery transaction per lane")

        // Plans of the most frequent single-query lanes; sequential scans disabled to expose index use.
        listOf("ChatTimeoutJob", "InactivityCheckJob").forEach { name ->
            idle.getValue(name).sql.filterNot { it.contains("shedlock", ignoreCase = true) }.forEach { sql ->
                explain(sql).forEach { println("B2-PLAN | $name | $it") }
            }
        }
    }

    /** Generic plan of a captured candidate query, with sequential scans disabled to expose index use. */
    private fun explain(sql: String): List<String> {
        var parameters = 0
        val numbered = sql.replace(Regex("\\?")) { "$" + (++parameters) }
        val arguments = List(parameters) { "null" }.joinToString(", ")
        return TransactionTemplate(manager).execute {
            jdbcTemplate.execute("set local plan_cache_mode = force_generic_plan")
            jdbcTemplate.execute("set local enable_seqscan = off")
            jdbcTemplate.execute("prepare b2_candidate as $numbered")
            try {
                jdbcTemplate.queryForList("explain execute b2_candidate($arguments)", String::class.java).filterNotNull()
            } finally {
                jdbcTemplate.execute("deallocate b2_candidate")
            }
        }!!
    }

    @Test
    fun autocommitLocksKeepDistributedExclusion() {
        val rounds = 5
        val instances = 8
        val pool = Executors.newFixedThreadPool(instances)
        // Separate providers model separate instances. Round 0 races the INSERT ... ON CONFLICT path
        // for a missing record; later rounds race the cached UPDATE path on an expired record.
        val providers = List(instances) { ShedLockConfig.shedLockProvider(dataSource) }
        val name = "B2Race-${UUID.randomUUID()}"
        try {
            repeat(rounds) { round ->
                if (round > 0) releaseLock(name)
                val barrier = CyclicBarrier(instances)
                val results = providers.map { provider ->
                    CompletableFuture.supplyAsync({
                        barrier.await(10, TimeUnit.SECONDS)
                        provider.lock(lockConfiguration(name, Duration.ofMinutes(1)))
                    }, pool)
                }.map { it.get(30, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it.isPresent }, "round $round: exactly one instance acquires")
                results.first { it.isPresent }.get().unlock()
                assertTrue(providers.all { it.lock(lockConfiguration(name)).isEmpty }, "lockAtLeastFor keeps it held")
            }
        } finally {
            pool.shutdownNow()
        }

        val provider = ShedLockConfig.shedLockProvider(dataSource)
        val released = "B2Release"
        provider.lock(lockConfiguration(released)).orElseThrow().unlock()
        assertTrue(provider.lock(lockConfiguration(released)).isPresent, "released lock is acquirable again")
        releaseLock(released)

        // A failing job body still releases the lock.
        assertThrows(IllegalStateException::class.java) {
            DefaultLockingTaskExecutor(provider).executeWithLock(Runnable { error("job failure") }, lockConfiguration(released))
        }
        assertTrue(provider.lock(lockConfiguration(released)).isPresent, "lock released after body failure")
        releaseLock(released)

        // Inside an application transaction the lock commits independently, as with ShedLock's default.
        val nested = "B2Nested"
        assertThrows(IllegalStateException::class.java) {
            TransactionTemplate(manager).execute {
                assertTrue(provider.lock(lockConfiguration(nested, Duration.ofMinutes(1))).isPresent)
                error("caller rolls back")
            }
        }
        assertFalse(ShedLockConfig.shedLockProvider(dataSource).lock(lockConfiguration(nested)).isPresent,
            "lock acquired inside a rolled-back caller transaction stays committed")
    }

    @Test
    fun lockProviderKeepsTransactionalLocksWhenAutocommitIsDisabled() {
        // Isolated pool against the same test database; the application's pool is untouched.
        val shared = dataSource.unwrap(HikariDataSource::class.java)
        val applicationName = "b2-shedlock-no-autocommit"
        val isolated = HikariDataSource(HikariConfig().apply {
            jdbcUrl = shared.jdbcUrl
            username = shared.username
            password = shared.password
            isAutoCommit = false
            maximumPoolSize = 2
            poolName = applicationName
            addDataSourceProperty("ApplicationName", applicationName)
        })
        isolated.use { pool ->
            val provider = ShedLockConfig.shedLockProvider(JdbcStatementRecorder.RecordingDataSource(pool))
            // Holds here are one to five minutes; the 30s margin absorbs JVM/container clock skew.
            fun lockUntilIsFuture(name: String) = jdbcTemplate.queryForObject(
                "select lock_until > now() + interval '30 seconds' from shedlock where name = ?", Boolean::class.java, name
            )
            val name = "B2NoAutocommit-${UUID.randomUUID()}"

            // First use takes the INSERT path, later ones the UPDATE path; each must commit on its own.
            val (firstLock, first) = JdbcStatementRecorder.record {
                provider.lock(lockConfiguration(name)).orElseThrow()
            }
            assertEquals(1 to 1, first.statementCount to first.serverTransactions, "insert runs in its own transaction")
            assertEquals(true, lockUntilIsFuture(name), "insert committed: visible to another connection")
            val (_, unlock) = JdbcStatementRecorder.record { firstLock.unlock() }
            assertEquals(1 to 1, unlock.statementCount to unlock.serverTransactions)
            assertEquals(false, lockUntilIsFuture(name), "unlock committed")

            val (_, cycle) = JdbcStatementRecorder.record {
                provider.lock(lockConfiguration(name, Duration.ofMinutes(1))).orElseThrow().unlock()
            }
            assertEquals(2 to 2, cycle.statementCount to cycle.serverTransactions, "ShedLock's default transactions")
            assertEquals(true, lockUntilIsFuture(name), "lockAtLeastFor hold committed")
            assertTrue(ShedLockConfig.shedLockProvider(dataSource).lock(lockConfiguration(name)).isEmpty,
                "an autocommit instance sees the committed hold")
            assertTrue(provider.lock(lockConfiguration(name)).isEmpty, "held lock is not acquired again")

            val openTransactions = jdbcTemplate.queryForObject(
                "select count(*) from pg_stat_activity where application_name = ? and state like 'idle in transaction%'",
                Int::class.java, applicationName
            )
            assertEquals(0, openTransactions, "no pooled connection is left inside a transaction")
        }
    }

    @Test
    fun secondChatDeadlineLaneKeepsBatchBacklogAndStatementSnapshots() {
        val job = context.getBean(SecondChatLifecycleJob::class.java)
        // The discovery transaction relies on PostgreSQL's default READ COMMITTED isolation.
        val isolation = TransactionTemplate(manager).apply { isReadOnly = true }.execute {
            jdbcTemplate.queryForObject("show transaction_isolation", String::class.java)
        }
        assertEquals("read committed", isolation)
        val fixtures = List(4) { TransactionTemplate(manager).execute { createActiveSecondChat() }!! }
        val due = fixtures.take(3)
        val late = fixtures.last()
        val base = OffsetDateTime.now()
        due.forEachIndexed { index, chat -> setTimeout(chat.secondChatId, base.minusMinutes(5).plusSeconds(index.toLong())) }

        // The late chat becomes due, with the earliest deadline, only after the first discovery query
        // already ran in the shared read-only transaction. The later timeout query still returns it:
        // each READ COMMITTED statement takes its own snapshot, as with one transaction per query.
        var discoveryStatements = 0
        SnapshotSqlInspector.observer.set {
            discoveryStatements += 1
            if (discoveryStatements == 2) {
                CompletableFuture.runAsync { setTimeout(late.secondChatId, base.minusMinutes(10)) }
                    .get(10, TimeUnit.SECONDS)
            }
        }
        val first = try { job.processSecondChatDeadlines() } finally { SnapshotSqlInspector.observer.remove() }
        assertTrue(discoveryStatements >= 7)
        assertEquals(2, first.processed, "batch size 2 bounds the run although 4 chats are due: $first")
        assertEquals(0, first.failed)
        val endedInFirstRun = fixtures.map { it.secondChatId }
            .filter { chatRepository.findById(it).orElseThrow().status != ChatStatus.ACTIVE }
        assertEquals(setOf(late.secondChatId, due.first().secondChatId), endedInFirstRun.toSet(),
            "earliest deadlines first, including the chat that became due after discovery began")

        // Backlog drains on later runs; once settled, repeated runs are no-ops.
        var runs = 1
        while (fixtures.any { chatRepository.findById(it.secondChatId).orElseThrow().status == ChatStatus.ACTIVE }) {
            assertTrue(runs++ < 5, "backlog drains in bounded runs")
            assertEquals(0, job.processSecondChatDeadlines().failed)
        }
        val terminal = fixtures.associate { it.secondChatId to chatRepository.findById(it.secondChatId).orElseThrow().endedReason }
        repeat(2) {
            val replay = job.processSecondChatDeadlines()
            assertEquals(0, replay.processed, "terminal chats are not candidates again")
        }
        fixtures.forEach {
            assertEquals(terminal[it.secondChatId], chatRepository.findById(it.secondChatId).orElseThrow().endedReason,
                "terminal reason is preserved on replay")
        }
    }

    private fun setTimeout(chatId: UUID, timeoutAt: OffsetDateTime) =
        jdbcTemplate.update("update chats set timeout_at = ? where id = ?", timeoutAt, chatId)
}
