package com.eolentislabs.eolent.mail.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.http.EolentHttpAutoConfiguration
import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.mail.application.MailDispatcher
import com.eolentislabs.eolent.mail.application.MailOptions
import com.eolentislabs.eolent.mail.application.MailSettingsResolver
import com.eolentislabs.eolent.mail.application.MailStore
import com.eolentislabs.eolent.mail.application.MailTransport
import com.eolentislabs.eolent.mail.infrastructure.AngusMailTransport
import com.eolentislabs.eolent.mail.infrastructure.JdbcMailSender
import com.eolentislabs.eolent.mail.infrastructure.JdbcMailStore
import com.eolentislabs.eolent.mail.infrastructure.MailDispatcherLifecycle
import com.eolentislabs.eolent.mail.infrastructure.MailTls
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.simple.JdbcClient
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** `eolent.mail.*`: the delivery of queued e-mail (hub `spec/mail.md` section 4). The relay itself is the settings `Mail.Smtp.*`. */
@ConfigurationProperties("eolent.mail")
public data class MailProperties(
    /** False keeps the queue and the settings and sends nothing from this instance. */
    val deliver: Boolean = true,
    /** How often the dispatcher looks for due messages. */
    val pollInterval: Duration = Duration.ofSeconds(1),
    val sendTimeout: Duration = Duration.ofSeconds(DEFAULT_SEND_SECONDS),
    val retryDelay: Duration = Duration.ofSeconds(DEFAULT_RETRY_SECONDS),
    val maxRetryDelay: Duration = Duration.ofHours(1),
    val maxAttempts: Int = DEFAULT_ATTEMPTS,
    val maxConcurrentSends: Int = DEFAULT_CONCURRENT,
    val retention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
    /**
     * The authorities of a relay on a private network whose certificate does not come from a public authority: a PEM file of
     * one or more certificates, trusted in addition to the Java runtime's. The chain, the validity and the host name are
     * still checked, and STARTTLS is still required.
     */
    val trustedAuthorities: Path? = null,
    /**
     * Whether the relay's certificate is checked for revocation (on by default). The check gives way only when no revocation
     * information can be had, as for an authority of your own that publishes none; a revoked certificate is refused.
     */
    val checkCertificateRevocation: Boolean = true,
) {
    public fun options(): MailOptions = MailOptions(sendTimeout, retryDelay, maxRetryDelay, maxAttempts, maxConcurrentSends, retention)

    private companion object {
        const val DEFAULT_SEND_SECONDS = 30L
        const val DEFAULT_RETRY_SECONDS = 30L
        const val DEFAULT_ATTEMPTS = 10
        const val DEFAULT_CONCURRENT = 4
        const val DEFAULT_RETENTION_DAYS = 30L
    }
}

/**
 * The mail module (hub ADR 0027): the message table, the kernel's [MailSender] that queues in the caller's unit of work, the
 * dispatcher that sends after the commit over SMTP with STARTTLS (relay and password are the settings `Mail.Smtp.*`), and the
 * host job `Mail.Messages.Prune`. The relay is an outgoing client named `mail`: a private network is reached only when
 * `eolent.outgoing-addresses.clients.mail.allowed-networks` lists it.
 */
@AutoConfiguration(
    after = [EolentUnitOfWorkAutoConfiguration::class, EolentSettingsAutoConfiguration::class, EolentHttpAutoConfiguration::class],
)
@EnableConfigurationProperties(MailProperties::class)
public class MailAutoConfiguration {
    @Bean
    public fun eolentMailSchema(): ModuleSchema = ModuleSchema("mail")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentMailStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): JdbcMailStore = JdbcMailStore(JdbcClient.create(dataSource), schema.vendor)

    @Bean
    @ConditionalOnMissingBean(MailSender::class)
    public fun eolentMailSender(
        store: MailStore,
        ids: ObjectProvider<IdGenerator>,
        clock: ObjectProvider<Clock>,
    ): JdbcMailSender = JdbcMailSender(store, ids.getIfAvailable { UuidV7Generator() }, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentMailSettingsResolver(
        settings: Settings,
        environment: Environment,
    ): MailSettingsResolver =
        MailSettingsResolver(settings, !environment.acceptsProfiles(Profiles.of("production", "prod"))) { tenant ->
            logTenantSenderIgnored(tenant)
        }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentMailTransport(
        clients: EolentHttpClients,
        properties: MailProperties,
    ): MailTransport =
        AngusMailTransport(
            clients.addressPolicy(AngusMailTransport.CLIENT_NAME),
            properties.options(),
            MailTls.socketFactory(properties.trustedAuthorities, properties.checkCertificateRevocation),
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentMailDispatcher(
        store: MailStore,
        resolver: MailSettingsResolver,
        transport: MailTransport,
        unitOfWork: UnitOfWork,
        properties: MailProperties,
        clock: ObjectProvider<Clock>,
    ): MailDispatcher =
        MailDispatcher(store, resolver, transport, unitOfWork, clock.getIfAvailable { Clock.systemUTC() }, properties.options())

    @Bean
    @ConditionalOnProperty(prefix = "eolent.mail", name = ["deliver"], havingValue = "true", matchIfMissing = true)
    public fun eolentMailDispatcherLifecycle(
        dispatcher: MailDispatcher,
        properties: MailProperties,
    ): MailDispatcherLifecycle = MailDispatcherLifecycle({ dispatcher.round() }, properties.pollInterval)

    /** Removes messages that ended longer ago than the retention, in batches. Safe to repeat. */
    @Bean
    public fun eolentMailPrune(
        store: MailStore,
        properties: MailProperties,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        JobRegistration(
            "Mail.Messages.Prune",
            EolentJob { context ->
                val before = clock.getIfAvailable { Clock.systemUTC() }.instant() - properties.retention
                do {
                    context.checkNotCancelled()
                    val removed = store.prune(before, BATCH)
                } while (removed >= BATCH)
            },
        )

    private companion object {
        const val BATCH = 1000

        // The tenant, never the address (`spec/mail.md` section 2).
        fun logTenantSenderIgnored(tenant: UUID) {
            System
                .getLogger(MailAutoConfiguration::class.java.name)
                .log(
                    System.Logger.Level.WARNING,
                    "The sender address that tenant $tenant set (Mail.Sender.Address) is not in a domain of " +
                        "Mail.Sender.TenantDomains and is ignored",
                )
        }
    }
}
