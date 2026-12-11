package com.reals.backend.integration.postgres

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.CallableStatement
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import javax.sql.DataSource
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/**
 * Test-only JDBC recorder. It wraps the application DataSource so Hibernate, JdbcTemplate and
 * ShedLock statements are all observed at the JDBC boundary, which Hibernate statistics alone miss.
 *
 * A "server transaction" is an explicit transaction that executed at least one statement. The
 * PostgreSQL JDBC driver sends BEGIN with the first statement and skips COMMIT for an empty
 * transaction, so [Recording.serverStatements] estimates what `pg_stat_statements` (with utility
 * tracking) sees: executed statements plus one BEGIN and one COMMIT/ROLLBACK per server transaction.
 * Hikari validation and keepalive queries run below this wrapper and are not counted.
 */
object JdbcStatementRecorder {
    class Recording {
        val statements: MutableList<String> = mutableListOf()
        var serverTransactions = 0
        var autocommitStatements = 0
        var connections = 0
        /** Statement and transaction counts when the request left the security filter chain. */
        var authenticationStatements: Int? = null
        var authenticationTransactions: Int? = null

        val statementCount get() = statements.size
        val serverStatements get() = statements.size + 2 * serverTransactions
        fun count(predicate: (String) -> Boolean) = statements.count(predicate)
        override fun toString() =
            "statements=$statementCount transactions=$serverTransactions autocommit=$autocommitStatements " +
                "connections=$connections server=$serverStatements"
    }

    @Volatile
    private var active: Recording? = null

    fun <T> record(block: () -> T): Pair<T, Recording> {
        val recording = Recording()
        check(active == null) { "Nested JDBC recordings are not supported" }
        active = recording
        try {
            return block() to recording
        } finally {
            active = null
        }
    }

    /** Called by a test filter placed after the security chain to split authentication from endpoint work. */
    fun markEndpointPhase() {
        val recording = active ?: return
        synchronized(recording) {
            if (recording.authenticationStatements == null) {
                recording.authenticationStatements = recording.statementCount
                recording.authenticationTransactions = recording.serverTransactions
            }
        }
    }

    private fun onStatement(sql: String, autocommit: Boolean) {
        val recording = active ?: return
        synchronized(recording) {
            recording.statements += sql.replace(Regex("\\s+"), " ").trim()
            if (autocommit) recording.autocommitStatements += 1
        }
    }

    private fun onServerTransaction() {
        val recording = active ?: return
        synchronized(recording) { recording.serverTransactions += 1 }
    }

    private fun onConnection() {
        val recording = active ?: return
        synchronized(recording) { recording.connections += 1 }
    }

    class RecordingDataSource(private val delegate: DataSource) : DataSource by delegate {
        override fun getConnection(): Connection = wrap(delegate.connection)
        override fun getConnection(username: String?, password: String?): Connection =
            wrap(delegate.getConnection(username, password))

        override fun <T : Any?> unwrap(iface: Class<T>): T =
            if (iface.isInstance(this)) iface.cast(this) else delegate.unwrap(iface)

        override fun isWrapperFor(iface: Class<*>): Boolean =
            iface.isInstance(this) || delegate.isWrapperFor(iface)

        private fun wrap(connection: Connection): Connection {
            onConnection()
            return Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
                ConnectionHandler(connection)
            ) as Connection
        }
    }

    private class ConnectionHandler(private val target: Connection) : InvocationHandler {
        var autocommit: Boolean = target.autoCommit
        var pending = 0

        fun executed(sql: String) {
            onStatement(sql, autocommit)
            if (!autocommit) pending += 1
        }

        private fun endTransaction() {
            if (pending > 0) onServerTransaction()
            pending = 0
        }

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "commit", "rollback" -> if (args.isNullOrEmpty()) endTransaction()
                "setAutoCommit" -> {
                    val enabled = args!![0] as Boolean
                    if (enabled && !autocommit) endTransaction()
                    autocommit = enabled
                }
                "close" -> endTransaction()
            }
            val result = try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (ex: InvocationTargetException) {
                throw ex.targetException
            }
            return when {
                result is CallableStatement && method.name == "prepareCall" ->
                    statementProxy(result, CallableStatement::class.java, args!![0] as String)
                result is PreparedStatement && method.name == "prepareStatement" ->
                    statementProxy(result, PreparedStatement::class.java, args!![0] as String)
                result is Statement && method.name == "createStatement" ->
                    statementProxy(result, Statement::class.java, null)
                else -> result
            }
        }

        private fun statementProxy(statement: Statement, type: Class<out Statement>, sql: String?): Any =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type), StatementHandler(statement, sql, this))
    }

    private class StatementHandler(
        private val target: Statement,
        private val preparedSql: String?,
        private val connection: ConnectionHandler
    ) : InvocationHandler {
        private val batch = mutableListOf<String>()

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val name = method.name
            when {
                name == "addBatch" -> batch += (args?.firstOrNull() as? String) ?: preparedSql.orEmpty()
                name == "executeBatch" || name == "executeLargeBatch" -> {
                    batch.forEach(connection::executed)
                    batch.clear()
                }
                name.startsWith("execute") ->
                    connection.executed((args?.firstOrNull() as? String) ?: preparedSql.orEmpty())
            }
            return try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (ex: InvocationTargetException) {
                throw ex.targetException
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Config {
        companion object {
            @Bean
            @JvmStatic
            fun jdbcStatementRecorderPostProcessor(): BeanPostProcessor = object : BeanPostProcessor {
                override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                    if (bean is DataSource && bean !is RecordingDataSource) RecordingDataSource(bean) else bean
            }
        }
    }
}
