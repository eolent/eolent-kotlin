package com.eolentislabs.eolent.webhooks.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.data.SecretColumnRows
import com.eolentislabs.eolent.data.SecretProtectorHolder
import com.eolentislabs.eolent.http.EolentHttpAutoConfiguration
import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.http.OutgoingAddressPolicy
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import com.eolentislabs.eolent.webhooks.application.TargetCheck
import com.eolentislabs.eolent.webhooks.application.WebhookOptions
import com.eolentislabs.eolent.webhooks.application.WebhookSecrets
import com.eolentislabs.eolent.webhooks.application.WebhookService
import com.eolentislabs.eolent.webhooks.infrastructure.JdbcWebhookStore
import com.eolentislabs.eolent.webhooks.infrastructure.WebhookDispatcher
import com.eolentislabs.eolent.webhooks.infrastructure.WebhookDispatcherLifecycle
import com.eolentislabs.eolent.webhooks.infrastructure.WebhookSubscriber
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration
import javax.sql.DataSource

/** `eolent.webhooks.*`: deliveries (hub `spec/events.md` section 9). */
@ConfigurationProperties("eolent.webhooks")
public data class WebhooksProperties(
    /** False keeps the operations and the delivery rows and sends nothing from this instance. */
    val deliver: Boolean = true,
    val rotationOverlap: Duration = Duration.ofHours(DEFAULT_OVERLAP_HOURS),
    val retryPeriod: Duration = Duration.ofDays(DEFAULT_PERIOD_DAYS),
    val pausePeriod: Duration = Duration.ofDays(DEFAULT_PERIOD_DAYS),
    val requestTimeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
    val firstRetryDelay: Duration = Duration.ofSeconds(DEFAULT_FIRST_RETRY_SECONDS),
    val maxInFlight: Int = DEFAULT_IN_FLIGHT,
    val retention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
    /** How often the dispatcher looks for due deliveries. */
    val pollInterval: Duration = Duration.ofMillis(DEFAULT_POLL_MILLIS),
) {
    public fun options(): WebhookOptions =
        WebhookOptions(
            rotationOverlap,
            retryPeriod,
            pausePeriod,
            requestTimeout,
            firstRetryDelay,
            maxInFlight = maxInFlight,
            retention = retention,
        )

    private companion object {
        const val DEFAULT_OVERLAP_HOURS = 24L
        const val DEFAULT_PERIOD_DAYS = 3L
        const val DEFAULT_TIMEOUT_SECONDS = 15L
        const val DEFAULT_FIRST_RETRY_SECONDS = 30L
        const val DEFAULT_IN_FLIGHT = 16
        const val DEFAULT_RETENTION_DAYS = 30L
        const val DEFAULT_POLL_MILLIS = 500L
    }
}

/**
 * The webhooks module (hub ADR 0021): its tables, the subscriber of every event that adds the deliveries, the dispatcher
 * that sends them, the operations, and the host jobs `Webhooks.Deliveries.Prune` and `Webhooks.Secrets.Reencrypt`. It
 * needs the key ring of secret settings (`eolent.secrets.*`): the signing secrets are stored protected with it.
 */
@AutoConfiguration(
    after = [EolentUnitOfWorkAutoConfiguration::class, EolentSettingsAutoConfiguration::class, EolentHttpAutoConfiguration::class],
)
@EnableConfigurationProperties(WebhooksProperties::class)
@Import(WebhooksController::class)
public class WebhooksAutoConfiguration {
    @Bean
    public fun eolentWebhooksSchema(): ModuleSchema = ModuleSchema("webhooks")

    // Declared as secret columns: a production host keeps its key ring, and the re-encryption jobs reach them.
    @Bean
    public fun eolentWebhookSecret(): SecretColumn = WebhookSecrets.CURRENT

    @Bean
    public fun eolentWebhookPreviousSecret(): SecretColumn = WebhookSecrets.PREVIOUS

    @Bean
    @ConditionalOnMissingBean
    public fun eolentWebhookStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): JdbcWebhookStore = JdbcWebhookStore(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    public fun eolentWebhookSubscriber(
        store: JdbcWebhookStore,
        clock: ObjectProvider<Clock>,
    ): WebhookSubscriber = WebhookSubscriber(store, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentWebhookService(
        store: JdbcWebhookStore,
        secrets: SecretProtectorHolder,
        records: RecordSecrets,
        addresses: OutgoingAddressPolicy,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
        properties: WebhooksProperties,
        clock: ObjectProvider<Clock>,
    ): WebhookService =
        WebhookService(
            store,
            requireKeys(secrets, records),
            TargetCheck { url, pointer -> addresses.checkInput(url, pointer) },
            unitOfWork,
            audit.ifAvailable,
            clock.getIfAvailable { Clock.systemUTC() },
            properties.options(),
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentWebhookDispatcher(
        store: JdbcWebhookStore,
        secrets: SecretProtectorHolder,
        records: RecordSecrets,
        clients: EolentHttpClients,
        unitOfWork: UnitOfWork,
        properties: WebhooksProperties,
        clock: ObjectProvider<Clock>,
    ): WebhookDispatcher =
        WebhookDispatcher(
            store,
            requireKeys(secrets, records),
            clients,
            unitOfWork,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
            properties.options(),
        )

    @Bean
    @ConditionalOnProperty(prefix = "eolent.webhooks", name = ["deliver"], havingValue = "true", matchIfMissing = true)
    public fun eolentWebhookDispatcherLifecycle(
        dispatcher: WebhookDispatcher,
        properties: WebhooksProperties,
    ): WebhookDispatcherLifecycle = WebhookDispatcherLifecycle(dispatcher, properties.pollInterval)

    /** Removes delivered and failed deliveries after the retention period. */
    @Bean
    public fun eolentWebhooksPrune(
        store: JdbcWebhookStore,
        properties: WebhooksProperties,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        JobRegistration(
            "Webhooks.Deliveries.Prune",
            EolentJob { context ->
                val before = clock.getIfAvailable { Clock.systemUTC() }.instant() - properties.retention
                do {
                    context.checkNotCancelled()
                    val removed = store.prune(before, BATCH)
                } while (removed >= BATCH)
            },
        )

    /**
     * Drops a previous secret whose overlap after a rotation has ended (it signs nothing any more), then writes signing
     * secrets protected with an older key of the ring, or under the purpose used before hub ADR 0026, again.
     */
    @Bean
    public fun eolentWebhooksReencrypt(
        store: JdbcWebhookStore,
        secrets: SecretProtectorHolder,
        records: RecordSecrets,
        rows: SecretColumnRows,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        JobRegistration(
            "Webhooks.Secrets.Reencrypt",
            EolentJob { context ->
                requireKeys(secrets, records)
                store.dropEndedSecrets(clock.getIfAvailable { Clock.systemUTC() }.instant())
                val written =
                    listOf(WebhookSecrets.CURRENT, WebhookSecrets.PREVIOUS).sumOf { column ->
                        rows.reencrypt(column, null) { context.checkNotCancelled() }.rewritten
                    }
                System
                    .getLogger(
                        WebhooksAutoConfiguration::class.java.name,
                    ).log(System.Logger.Level.INFO, "Re-encrypted $written signing secrets of webhook subscriptions")
            },
        )

    private companion object {
        const val BATCH = 500

        fun requireKeys(
            holder: SecretProtectorHolder,
            records: RecordSecrets,
        ): RecordSecrets {
            checkNotNull(holder.protector) {
                "The webhooks module stores its signing secrets with the key ring of secret settings: configure eolent.secrets " +
                    "(keys-path or inline-keys, and current-key)."
            }
            return records
        }
    }
}
