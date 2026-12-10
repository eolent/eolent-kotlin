package com.eolentislabs.eolent.webhooks.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.data.SecretProtectorHolder
import com.eolentislabs.eolent.http.EolentHttpAutoConfiguration
import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.http.OutgoingAddressPolicy
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.webhooks.application.TargetCheck
import com.eolentislabs.eolent.webhooks.application.WebhookOptions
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
        addresses: OutgoingAddressPolicy,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
        properties: WebhooksProperties,
        clock: ObjectProvider<Clock>,
    ): WebhookService =
        WebhookService(
            store,
            protector(secrets),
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
        clients: EolentHttpClients,
        unitOfWork: UnitOfWork,
        properties: WebhooksProperties,
        clock: ObjectProvider<Clock>,
    ): WebhookDispatcher =
        WebhookDispatcher(store, protector(secrets), clients, unitOfWork, clock.getIfAvailable { Clock.systemUTC() }, properties.options())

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
     * Writes signing secrets protected with an older key of the ring again with the current one, and drops a previous
     * secret whose overlap after a rotation has ended (it signs nothing any more).
     */
    @Bean
    public fun eolentWebhooksReencrypt(
        store: JdbcWebhookStore,
        secrets: SecretProtectorHolder,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        JobRegistration(
            "Webhooks.Secrets.Reencrypt",
            EolentJob { context ->
                val protector = protector(secrets)
                var written = 0
                val now = clock.getIfAvailable { Clock.systemUTC() }.instant()
                for (subscription in store.allSubscriptions()) {
                    context.checkNotCancelled()
                    val ended = subscription.previousSecretProtected != null && subscription.previousSecretUntil?.isAfter(now) != true
                    val previous = subscription.previousSecretProtected?.takeUnless { ended }
                    val old = listOfNotNull(subscription.secretProtected, previous)
                    if (old.none(protector::needsReencryption) && !ended) continue
                    val again = { value: String ->
                        protector.protect(WebhookService.PURPOSE, protector.unprotect(WebhookService.PURPOSE, value))
                    }
                    if (store.replaceSecrets(
                            subscription,
                            again(subscription.secretProtected),
                            previous?.let(again),
                        )
                    ) {
                        written++
                    }
                }
                System
                    .getLogger(
                        WebhooksAutoConfiguration::class.java.name,
                    ).log(System.Logger.Level.INFO, "Re-encrypted the secrets of $written webhook subscriptions")
            },
        )

    private companion object {
        const val BATCH = 500

        fun protector(holder: SecretProtectorHolder): SecretProtector =
            checkNotNull(holder.protector) {
                "The webhooks module stores its signing secrets with the key ring of secret settings: configure eolent.secrets " +
                    "(keys-path or inline-keys, and current-key)."
            }
    }
}
