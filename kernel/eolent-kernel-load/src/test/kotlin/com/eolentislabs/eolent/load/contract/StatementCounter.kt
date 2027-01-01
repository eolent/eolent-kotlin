package com.eolentislabs.eolent.load.contract

import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Counts what the application sends to its database: the calls that wait for an answer (round trips), and the
 * statements they carry by kind. A batch of a hundred inserts is one round trip and a hundred statements.
 */
object Statements {
    private val trips = AtomicInteger()
    private val kinds = ConcurrentHashMap<String, AtomicInteger>()

    fun reset() {
        trips.set(0)
        kinds.clear()
    }

    val roundTrips: Int get() = trips.get()

    /** Statements by kind, the most frequent first. */
    fun byKind(): List<Pair<String, Int>> = kinds.map { it.key to it.value.get() }.sortedByDescending { it.second }

    internal fun sent(statements: List<String>) {
        trips.incrementAndGet()
        statements.forEach { kinds.computeIfAbsent(kind(it)) { AtomicInteger() }.incrementAndGet() }
    }

    private val TABLE = Regex("(?i)\\b(?:from|into|update)\\s+([a-z_0-9.]+)")

    private fun kind(sql: String): String {
        val words = sql.trim().split(Regex("\\s+"))
        val verb = words.first().lowercase()
        if (verb in setOf("savepoint", "release", "rollback", "set", "commit")) {
            return words.take(if (verb == "savepoint") 1 else 2).joinToString(" ").lowercase()
        }
        return "$verb ${TABLE.find(sql)?.groupValues?.get(1)?.lowercase().orEmpty()}"
    }
}

/** Put into an application under test: every connection of its data source is counted. */
@Suppress("UtilityClassWithPublicConstructor") // Spring makes one.
open class CountingStatements {
    companion object {
        @Bean
        @JvmStatic
        fun countedDataSource(): BeanPostProcessor =
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any = if (bean is DataSource) counting(bean) else bean
            }

        private fun counting(target: DataSource): DataSource =
            proxy(DataSource::class.java) { method, args ->
                val result = method.forward(target, args)
                if (result is Connection) connection(result) else result
            }

        // A commit is a round trip only when a statement went before it: the drivers send nothing else.
        private fun connection(target: Connection): Connection {
            var open = false
            val sent = { statements: List<String> ->
                open = !target.autoCommit
                Statements.sent(statements)
            }
            return proxy(Connection::class.java) { method, args ->
                if (method.name == "commit" && open) Statements.sent(listOf("commit"))
                if (method.name == "commit" || method.name == "rollback") open = false
                val result = method.forward(target, args)
                when (result) {
                    is PreparedStatement -> statement(PreparedStatement::class.java, result, args.first() as String, sent)
                    is Statement -> statement(Statement::class.java, result, null, sent)
                    else -> result
                }
            }
        }

        private fun <S : Statement> statement(
            type: Class<S>,
            target: S,
            prepared: String?,
            sent: (List<String>) -> Unit,
        ): S {
            val batch = mutableListOf<String>()
            return proxy(type) { method, args ->
                when {
                    method.name == "addBatch" -> {
                        batch += args.firstOrNull() as? String ?: prepared.orEmpty()
                    }

                    method.name == "executeBatch" || method.name == "executeLargeBatch" -> {
                        sent(batch.toList())
                        batch.clear()
                    }

                    method.name.startsWith("execute") -> {
                        sent(listOf(args.firstOrNull() as? String ?: prepared.orEmpty()))
                    }
                }
                method.forward(target, args)
            }
        }

        private fun <T> proxy(
            type: Class<T>,
            call: (java.lang.reflect.Method, Array<Any?>) -> Any?,
        ): T =
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                    when (method.name) {
                        "equals" -> self === args[0]
                        "hashCode" -> System.identityHashCode(self)
                        else -> call(method, args ?: emptyArray())
                    }
                },
            )

        private fun java.lang.reflect.Method.forward(
            target: Any,
            args: Array<Any?>,
        ): Any? =
            try {
                this.invoke(target, *args)
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
    }
}
