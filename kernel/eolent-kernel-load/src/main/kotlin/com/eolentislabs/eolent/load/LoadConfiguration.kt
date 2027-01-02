package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.loading.LoadFileAdder
import com.eolentislabs.eolent.kernel.loading.LoadProgramMarker
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.web.security.EolentSecurityAutoConfiguration
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.Banner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.orm.jpa.SharedEntityManagerCreator
import java.util.Locale
import javax.sql.DataSource

/**
 * Makes an application a load program (hub `spec/load.md` section 2): import it, or start the program with
 * [LoadProgram]. A web application that has it does not start.
 */
@Configuration(proxyBeanMethods = false)
public class EolentLoadConfiguration {
    @Bean
    public fun eolentLoadProgramMarker(): LoadProgramMarker = LoadProgramMarker()

    public companion object {
        /** A create takes its identifiers from `IdGenerator`: inside a load it answers the derived ones first. */
        @Bean
        @JvmStatic
        public fun eolentLoadIds(): BeanPostProcessor =
            object : BeanPostProcessor {
                override fun postProcessAfterInitialization(
                    bean: Any,
                    beanName: String,
                ): Any = if (bean is IdGenerator) IdGenerator { LoadScope.nextRecordId() ?: bean.next() } else bean
            }
    }
}

/**
 * The builder of a load program: the application itself, with its modules and their services, listening on no port and
 * running nothing beside the load, such as the delivery of events or mail, or the scheduler of jobs.
 */
public object LoadProgram {
    private val SETTINGS =
        mapOf(
            "server.port" to "-1",
            "management.server.port" to "-1",
            "eolent.data.outbox.dispatch" to "false",
            "eolent.jobs.enabled" to "false",
            "eolent.mail.deliver" to "false",
            "eolent.webhooks.deliver" to "false",
        )

    public fun application(vararg sources: Class<*>): SpringApplicationBuilder =
        SpringApplicationBuilder(*sources, EolentLoadConfiguration::class.java).initializers(
            ApplicationContextInitializer<ConfigurableApplicationContext> {
                it.environment.propertySources.addFirst(MapPropertySource("eolentLoadProgram", SETTINGS))
            },
        )

    private val SILENCED =
        listOf(
            "org.springframework.boot.SpringApplication",
            "org.springframework.boot.diagnostics.LoggingFailureAnalysisReporter",
            // A load program listens on no port, but an application with controllers still sets its web context up.
            "org.springframework.boot.tomcat.servlet.DeferredServletContainerInitializers",
            "org.hibernate.engine.jdbc.spi.SqlExceptionHelper",
            "org.hibernate.orm.jdbc.error",
            // An application context warns of a start that fails with the whole failure.
            "org.springframework.context.annotation.AnnotationConfigApplicationContext",
            "org.springframework.boot.web.server.servlet.context",
            "org.springframework.boot.web.server.reactive.context",
        ).associate { "logging.level.$it" to "off" }

    private val LOGGING = mapOf("logging.level.root" to "warn", "logging.level.com.eolentislabs.eolent.load" to "info")

    /**
     * The whole program: starts [application] with [sources], runs the command line [args] and ends it. Returns the exit
     * code. Standard output holds the answer of the command only; what the application logs or prints goes to standard
     * error, at `warn` unless the person says otherwise (`-Dlogging.level.root`, `LOGGING_LEVEL_ROOT`).
     *
     * For the `main` of a load program only: it redirects the standard output of the whole process while it runs.
     */
    public fun run(
        args: Array<String>,
        vararg sources: Class<*>,
    ): Int {
        val answer = System.out
        System.setOut(System.err)
        // These say the database's own message, which can repeat a value, or the failure that is said below.
        val set =
            (LOGGING + SILENCED).filterKeys { System.getProperty(it) == null && System.getenv(variable(it)) == null }.onEach {
                System.setProperty(it.key, it.value)
            }
        return try {
            // The words of the command are not handed to Spring: a value such as --folder would become a property.
            val started =
                try {
                    application(*sources).bannerMode(Banner.Mode.OFF).run()
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
                ) {
                    return LoadCommandLine.couldNotStart(failure, args, LoadTerminal(output = answer))
                }
            started.use { LoadCommandLine.run(it, args, LoadTerminal(output = answer)) }
        } finally {
            set.keys.forEach(System::clearProperty)
            System.setOut(answer)
        }
    }

    private fun variable(property: String): String = property.replace('.', '_').uppercase(Locale.ROOT)
}

/** The runner of a load program; everything else is the application's own. */
@AutoConfiguration(after = [HibernateJpaAutoConfiguration::class, EolentSecurityAutoConfiguration::class])
@ConditionalOnBean(LoadProgramMarker::class)
public class EolentLoadAutoConfiguration {
    @Bean
    public fun eolentLoadRunner(
        unitOfWork: ObjectProvider<UnitOfWork>,
        entityManagerFactory: ObjectProvider<EntityManagerFactory>,
        dataSource: ObjectProvider<DataSource>,
        modules: ModuleSet,
        writers: ObjectProvider<LoadWriter<*>>,
        transforms: ObjectProvider<LoadTransform>,
        audit: ObjectProvider<AuditTrail>,
        tenancy: TenancyOptions,
        tenants: ObjectProvider<TenantDirectory>,
        series: ObjectProvider<LoadSeries>,
        sequences: ObjectProvider<SequenceAdmin>,
        users: ObjectProvider<LoadUserDirectory>,
        checks: ObjectProvider<LoadCheck>,
        files: ObjectProvider<LoadFileAdder>,
    ): LoadRunnerFactory =
        LoadRunnerFactory {
            val source = dataSource.getObject()
            val vendor = SqlVendor.of(source)
            LoadRunner(
                LoadContext(
                    unitOfWork.getObject(),
                    LoadRecords(SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory.getObject())),
                    LoadStore(JdbcClient.create(source), vendor),
                    source,
                    vendor,
                    modules,
                    writers.orderedStream().toList(),
                    transforms.orderedStream().toList(),
                    audit.ifAvailable,
                    tenancy,
                    tenants.ifAvailable,
                    series.orderedStream().toList(),
                    sequences.ifAvailable,
                    users.ifAvailable,
                    checks.orderedStream().toList(),
                    files.ifAvailable,
                ),
            )
        }
}

/** Gives the [LoadRunner] of this program, when the whole application has started. */
public fun interface LoadRunnerFactory {
    public fun runner(): LoadRunner
}
