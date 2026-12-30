package com.eolentislabs.eolent.load.contract

import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** The next commit of a batch of rows after [armed] reaches the database, and its answer is lost with the connection. */
object LostAnswer {
    val armed = AtomicBoolean()
    val lost = AtomicInteger()

    /** The SQL state of the failure the application gets. */
    @Volatile var state = "08006"
}

/** Put into an application under test: its connections lose the answer of the commit that [LostAnswer] names. */
@Suppress("UtilityClassWithPublicConstructor") // Spring makes one.
open class LosingCommits {
    companion object {
        @Bean
        @JvmStatic
        fun losingDataSource(): BeanPostProcessor =
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any = if (bean is DataSource) losing(bean) else bean
            }

        private fun losing(target: DataSource): DataSource =
            proxy(DataSource::class.java) { method, args ->
                val result = method.forward(target, args)
                if (result is Connection) connection(result) else result
            }

        // Only the commit of a batch of rows: it wrote map rows. A create may commit something of its own on the way.
        private fun connection(target: Connection): Connection {
            var mapped = false
            return proxy(Connection::class.java) { method, args ->
                if (method.name == "prepareStatement" && MAP_INSERT.containsMatchIn(args.first() as String)) mapped = true
                val result = method.forward(target, args)
                if (method.name == "commit" && mapped && LostAnswer.armed.compareAndSet(true, false)) {
                    LostAnswer.lost.incrementAndGet()
                    throw SQLException("the answer of the commit was lost", LostAnswer.state)
                }
                result
            }
        }

        private val MAP_INSERT = Regex("(?i)insert\\s+into\\s+[a-z_.]*load_map\\b")

        private fun <T> proxy(
            type: Class<T>,
            call: (Method, Array<Any?>) -> Any?,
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

        private fun Method.forward(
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
