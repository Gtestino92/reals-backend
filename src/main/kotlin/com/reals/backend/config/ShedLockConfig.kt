package com.reals.backend.config

import com.zaxxer.hikari.HikariDataSource
import javax.sql.DataSource
import net.javacrumbs.shedlock.core.LockProvider
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager

@Configuration
@Profile("!test")
@EnableSchedulerLock(defaultLockAtMostFor = "PT30S")
class ShedLockConfig {

    @Bean
    fun lockProvider(
        dataSource: DataSource
    ): LockProvider =
        shedLockProvider(dataSource)

    companion object {
        const val TABLE_NAME = "shedlock"

        /**
         * Same table, lock names, durations, lockedBy value and application-clock statements as
         * `JdbcTemplateLockProvider(dataSource, "shedlock")`. Each lock operation is a single atomic
         * statement: `INSERT ... ON CONFLICT DO UPDATE ... WHERE lock_until <= :now` on first use,
         * then `UPDATE ... WHERE name = :name AND lock_until <= :now` to acquire and one unlock
         * `UPDATE`. PostgreSQL row locking serializes competing statements and re-evaluates the
         * `lock_until` predicate, so exactly one instance acquires an expired lock.
         *
         * The default provider wraps every such statement in a REQUIRES_NEW transaction, adding a
         * BEGIN/COMMIT pair per statement. [AutocommitLockTransactionManager] runs it in JDBC
         * autocommit instead, which commits the same single statement atomically.
         */
        fun shedLockProvider(dataSource: DataSource): LockProvider {
            val configuration = JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(JdbcTemplate(dataSource))
                .withTableName(TABLE_NAME)
            // Autocommit lock statements are committed by the driver, so they are used only when the
            // pool is known to hand out autocommit connections; otherwise keep ShedLock's default.
            if (hasAutocommitConnections(dataSource)) {
                configuration.withTransactionManager(AutocommitLockTransactionManager(dataSource))
            }
            return JdbcTemplateLockProvider(configuration.build())
        }

        private fun hasAutocommitConnections(dataSource: DataSource): Boolean =
            dataSource.isWrapperFor(HikariDataSource::class.java) &&
                dataSource.unwrap(HikariDataSource::class.java).isAutoCommit
    }
}

/**
 * Transaction manager for ShedLock statements only. Outside an application transaction it opens
 * none, so the single lock statement runs in JDBC autocommit. If a lock method is ever invoked inside
 * an application transaction, it keeps ShedLock's default behavior: a separate REQUIRES_NEW
 * DataSource transaction that commits independently of the caller.
 */
internal class AutocommitLockTransactionManager(dataSource: DataSource) : PlatformTransactionManager {
    private val separateTransactions = DataSourceTransactionManager(dataSource)

    override fun getTransaction(definition: TransactionDefinition?): TransactionStatus =
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            separateTransactions.getTransaction(definition)
        } else {
            SimpleTransactionStatus(false)
        }

    override fun commit(status: TransactionStatus) {
        if (status is DefaultTransactionStatus) separateTransactions.commit(status)
    }

    override fun rollback(status: TransactionStatus) {
        if (status is DefaultTransactionStatus) separateTransactions.rollback(status)
    }
}
