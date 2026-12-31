package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.outbox.DeferredEvent
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.outbox.OutboxCollector
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.outbox.OutboxOptions
import com.eolentislabs.eolent.kernel.outbox.OutboxStore
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** Settings of the data layer (`eolent.data.*`). */
@ConfigurationProperties("eolent.data")
public data class EolentDataProperties(
    /** Migrate the kernel's own tables (`eolent_outbox`, ...) at startup, with their own Flyway history. */
    val migrate: Boolean = true,
    val outbox: Outbox = Outbox(),
    /**
     * The database, `postgresql` or `mysql`, when it must not be asked: the export of the API description sets it from
     * the JDBC URL so that nothing connects. Unset, the data layer reads it from a connection.
     */
    val vendor: String? = null,
    /**
     * Start, migrate and exit with 0 before any runner or request ([EolentMigrateOnly]): the one-shot migration step of a
     * deployment.
     */
    val migrateOnly: Boolean = false,
) {
    public data class Outbox(
        /** Run the dispatch loop in this process. */
        val dispatch: Boolean = true,
        /** How long the loop waits for a commit before it looks for due events anyway (retries, other instances). */
        val pollInterval: Duration = Duration.ofSeconds(1),
        /** How often delivered events older than the retention are pruned. */
        val pruneInterval: Duration = Duration.ofHours(1),
    )
}

/**
 * The unit of work and the outbox on the application's database: the kernel's tables ([EolentSchema]), the outbox table
 * and store, the [OutboxWriter] of audit entries, [UnitOfWork], and the dispatch loop that delivers committed events to
 * every [EventSubscriber] bean. Each bean backs off when the application declares its own.
 */
@AutoConfiguration(after = [HibernateJpaAutoConfiguration::class])
@ConditionalOnBean(DataSource::class, EntityManagerFactory::class, PlatformTransactionManager::class)
@EnableConfigurationProperties(EolentDataProperties::class)
@Suppress("TooManyFunctions")
public class EolentUnitOfWorkAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSchema(
        dataSource: DataSource,
        properties: EolentDataProperties,
        entityManagerFactory: ObjectProvider<EntityManagerFactory>,
        modules: ObjectProvider<ModuleSchema>,
        environment: Environment,
    ): EolentSchema {
        // Not dead code: asking for the entity manager factory creates it first, and Spring Boot makes that factory depend
        // on its Flyway initializer, so the application's own migrations run before the kernel's. Flyway refuses a first
        // migration of a schema that already has tables; the kernel's history is baselined instead, so this order works.
        entityManagerFactory.ifAvailable
        val vendor = properties.vendor?.let(SqlVendor::named) ?: SqlVendor.of(dataSource)
        return EolentSchema(dataSource, vendor, modules.orderedStream().toList()).also {
            // The export of the API description reaches no database (EolentDataExportSettings).
            if (properties.migrate) {
                it.migrate()
            } else if (environment.getProperty("eolent.openapi.export").isNullOrBlank()) {
                it.requireMarkTable()
            }
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutboxTable(
        dataSource: DataSource,
        schema: EolentSchema,
    ): OutboxTable = OutboxTable(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutboxSignal(): OutboxSignal = OutboxSignal()

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutboxStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): OutboxStore = JdbcOutboxStore(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutboxWriter(
        transactions: PlatformTransactionManager,
        table: OutboxTable,
        clock: ObjectProvider<Clock>,
        signal: OutboxSignal,
    ): OutboxWriter = JdbcOutboxWriter(transactions, table, clock.getIfAvailable { Clock.systemUTC() }, signal)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSequences(
        dataSource: DataSource,
        schema: EolentSchema,
    ): JdbcSequences = JdbcSequences(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentLoadErasure(
        dataSource: DataSource,
        schema: EolentSchema,
    ): LoadErasure = JdbcLoadErasure(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    public fun eolentLoadMarkPurge(
        dataSource: DataSource,
        schema: EolentSchema,
        factory: ObjectProvider<EntityManagerFactory>,
    ): DeletionHandler = LoadMarkPurge(JdbcClient.create(dataSource), schema.vendor) { factory.getObject() }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentIdempotencyStore(
        dataSource: DataSource,
        schema: EolentSchema,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
    ): JdbcIdempotencyStore {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        return JdbcIdempotencyStore(JdbcClient.create(dataSource), schema.vendor, ids.getIfAvailable { UuidV7Generator(time) }, time)
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentUnitOfWork(
        transactions: PlatformTransactionManager,
        entityManagerFactory: EntityManagerFactory,
        table: OutboxTable,
        events: ObjectProvider<EventEnvelopeFactory>,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
        signal: OutboxSignal,
        options: ObjectProvider<UnitOfWorkOptions>,
        sequences: JdbcSequences,
        idempotency: JdbcIdempotencyStore,
        handlers: ObjectProvider<DeletionHandler>,
        dataSource: DataSource,
    ): UnitOfWork {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        val idGenerator = ids.getIfAvailable { UuidV7Generator(time) }
        // Resolved now, so a factory whose events are misconfigured fails the startup, not the first unit of work.
        val factory = events.ifAvailable
        return JpaUnitOfWork(
            transactions,
            SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory),
            table,
            { factory?.let { OutboxCollector(it, idGenerator) } ?: NoEvents },
            time,
            signal,
            options.getIfAvailable { UnitOfWorkOptions() },
            sequences,
            idempotency,
            { handlers.orderedStream().toList() },
            dataSource,
        )
    }

    /** What answers a unique violation that no code of a module takes (`409 Eolent.Duplicate`). */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentUniqueRules(
        entityManagerFactory: ObjectProvider<EntityManagerFactory>,
        dataSource: ObjectProvider<DataSource>,
        tenancy: ObjectProvider<TenancyOptions>,
    ): UniqueRules = CatalogUniqueRules({ entityManagerFactory.ifAvailable }, { dataSource.ifAvailable }, { tenancy.ifAvailable })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutboxDispatcher(
        store: OutboxStore,
        subscribers: ObjectProvider<EventSubscriber>,
        options: ObjectProvider<OutboxOptions>,
        clock: ObjectProvider<Clock>,
    ): OutboxDispatcher =
        OutboxDispatcher(
            store,
            subscribers.orderedStream().toList(),
            options.getIfAvailable {
                OutboxOptions()
            },
            clock.getIfAvailable { Clock.systemUTC() },
        )

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "eolent.data.outbox", name = ["dispatch"], havingValue = "true", matchIfMissing = true)
    public fun eolentOutboxDispatchLoop(
        dispatcher: OutboxDispatcher,
        signal: OutboxSignal,
        options: ObjectProvider<OutboxOptions>,
        properties: EolentDataProperties,
        clock: ObjectProvider<Clock>,
        idempotency: JdbcIdempotencyStore,
    ): OutboxDispatchLoop {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        return OutboxDispatchLoop(
            dispatcher,
            options.getIfAvailable { OutboxOptions() }.batchSize,
            signal,
            properties.outbox.pollInterval,
            properties.outbox.pruneInterval,
            time,
        ) {
            // Expired keys, a batch at a time until a batch deletes fewer than its size.
            while (idempotency.pruneExpired(time.instant(), PRUNE_BATCH) >= PRUNE_BATCH) continue
        }
    }

    private companion object {
        const val PRUNE_BATCH = 500
    }

    /** The outbox of an application without an event factory (no module set): events cannot be published. */
    private object NoEvents : Outbox {
        override val pending: List<EventEnvelope> = emptyList()
        override val deferred: List<DeferredEvent> = emptyList()

        override fun add(envelope: EventEnvelope): Unit = refuse()

        override fun publish(
            type: String,
            data: Any,
            subject: String?,
        ): EventEnvelope = refuse()

        override fun publishAfterNumbering(
            type: String,
            subject: String?,
            data: () -> Any,
        ): UUID = refuse()

        override fun clear() {
            // Nothing is ever recorded.
        }

        private fun refuse(): Nothing =
            throw IllegalStateException("There is no EventEnvelopeFactory bean: add eolent-kernel-web, or declare one, to publish events.")
    }
}
