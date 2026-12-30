package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.jobs.api.JobsAutoConfiguration
import com.eolentislabs.eolent.jobs.api.JobsProperties
import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.manifest.ManifestEvent
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import javax.sql.DataSource

private const val PASSWORD_SETTING = "Kafka.Sasl.Password"

/**
 * The Kafka module (hub `spec/kafka.md`): its tables, the subscriber that writes chosen events to the topic out, the
 * reader of the topics in, and the queued jobs `Kafka.Messages.Send` and `Kafka.Messages.Handle`. With no topic
 * configured it does nothing, and the application starts while no broker can be reached.
 */
@AutoConfiguration(
    after = [
        EolentUnitOfWorkAutoConfiguration::class,
        EolentSettingsAutoConfiguration::class,
        JobsAutoConfiguration::class,
    ],
)
@EnableConfigurationProperties(KafkaProperties::class)
public class KafkaAutoConfiguration(
    private val properties: KafkaProperties,
    environment: Environment,
) {
    init {
        val problems = properties.problems().toMutableList()
        if (properties.isPlaintext && environment.acceptsProfiles(Profiles.of("production", "prod"))) {
            problems += "a production host connects with TLS (security-protocol SSL or SASL_SSL)"
        }
        check(problems.isEmpty()) { "eolent.kafka: " + problems.joinToString("; ") + "." }
    }

    @Bean
    public fun eolentKafkaSchema(): ModuleSchema = ModuleSchema("kafka")

    @Bean
    internal fun eolentKafkaStore(
        dataSource: DataSource,
        vendor: ObjectProvider<SqlVendor>,
    ): JdbcKafkaStore = JdbcKafkaStore(JdbcClient.create(dataSource), vendor.getIfAvailable { SqlVendor.of(dataSource) })

    @Bean
    internal fun eolentKafkaSender(settings: ObjectProvider<Settings>): ClientKafkaSender =
        ClientKafkaSender(properties) { password(settings) }

    @Bean
    internal fun eolentKafkaSubscriber(
        store: JdbcKafkaStore,
        unitOfWork: UnitOfWork,
        entries: JobEntries,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
    ): EventSubscriber {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        return KafkaSubscriber(properties, store, unitOfWork, entries, ids.getIfAvailable { UuidV7Generator(time) }, time)
    }

    @Bean
    internal fun eolentKafkaSendRegistration(
        store: JdbcKafkaStore,
        sender: ClientKafkaSender,
        modules: ModuleSet,
        clock: ObjectProvider<Clock>,
    ): JobRegistration = registration(SEND_JOB, store, modules, clock, sendStored(properties, sender))

    @Bean
    internal fun eolentKafkaHandleRegistration(
        store: JdbcKafkaStore,
        subscribers: ObjectProvider<EventSubscriber>,
        modules: ModuleSet,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        // The subscribers are asked for at run time: one of them may itself use the jobs.
        registration(HANDLE_JOB, store, modules, clock, handleStored { subscribers.orderedStream().toList() })

    @Bean
    internal fun eolentKafkaIntake(
        store: JdbcKafkaStore,
        modules: ModuleSet,
        tenants: ObjectProvider<TenantDirectory>,
        unitOfWork: UnitOfWork,
        entries: JobEntries,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
    ): KafkaIntake {
        val time = clock.getIfAvailable { Clock.systemUTC() }
        val published =
            modules.manifests
                .flatMap { it.events }
                .filter { it.direction == ManifestEvent.Direction.PUBLISHES }
                .map { it.name }
                .toSet()
        return KafkaIntake(
            properties,
            published,
            { tenants.getObject().findById(it)?.status == TenantStatus.ACTIVE },
            store,
            unitOfWork,
            entries,
            ids.getIfAvailable { UuidV7Generator(time) },
            time,
        )
    }

    @Bean
    internal fun eolentKafkaReader(
        intake: KafkaIntake,
        settings: ObjectProvider<Settings>,
        meters: ObjectProvider<MeterRegistry>,
    ): KafkaReader =
        KafkaReader(properties, { password(settings) }, intake, { topic ->
            meters.ifAvailable?.counter("eolent.kafka.refused", "topic", topic)?.increment()
        })

    @Bean
    internal fun eolentKafkaPruner(
        store: JdbcKafkaStore,
        jobs: JobsProperties,
        clock: ObjectProvider<Clock>,
    ): KafkaPruner = KafkaPruner(store, properties.deduplicationWindow, jobs.runRetention, clock.getIfAvailable { Clock.systemUTC() })

    private fun password(settings: ObjectProvider<Settings>): String? = settings.getObject().secret(PASSWORD_SETTING, SettingContext(null))

    private fun registration(
        name: String,
        store: JdbcKafkaStore,
        modules: ModuleSet,
        clock: ObjectProvider<Clock>,
        work: (KafkaMessageRow, JobContext) -> Unit,
    ): JobRegistration {
        val job = checkNotNull(modules.find("kafka")?.jobs?.firstOrNull { it.name == name }) { "The kafka manifest declares no $name." }
        val attempts = job.retry.maxAttempts
        return JobRegistration(name, StoredMessageJob(store, attempts, clock.getIfAvailable { Clock.systemUTC() }, work))
    }
}
