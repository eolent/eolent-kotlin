package com.eolentislabs.eolent.web.incoming

import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.web.EolentWebAutoConfiguration
import com.eolentislabs.eolent.web.ProblemWriter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import java.time.Clock

/**
 * The [IncomingWebhookFilter] of the application's [IncomingWebhookEndpoint] beans, before the request checks of the user
 * API: an incoming webhook carries no bearer token, its sender is checked by the signature.
 */
@AutoConfiguration(after = [EolentWebAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(IncomingWebhookEndpoint::class)
public class IncomingWebhooksAutoConfiguration {
    @Bean
    public fun eolentIncomingWebhookFilter(
        endpoints: ObjectProvider<IncomingWebhookEndpoint>,
        settings: ObjectProvider<Settings>,
        store: ObjectProvider<IdempotencyStore>,
        unitOfWork: ObjectProvider<UnitOfWork>,
        writer: ProblemWriter,
        clock: ObjectProvider<Clock>,
    ): FilterRegistrationBean<IncomingWebhookFilter> {
        val filter =
            IncomingWebhookFilter(
                endpoints.orderedStream().toList(),
                { settings.ifAvailable },
                { store.ifAvailable },
                { unitOfWork.ifAvailable },
                writer,
                clock.getIfAvailable { Clock.systemUTC() },
            )
        return FilterRegistrationBean(filter).apply { order = Ordered.HIGHEST_PRECEDENCE }
    }
}
