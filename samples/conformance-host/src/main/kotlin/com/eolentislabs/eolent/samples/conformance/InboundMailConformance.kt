package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.mail.InboundMailHandler
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.web.incoming.InboundMail
import com.eolentislabs.eolent.web.incoming.IncomingTenant
import com.eolentislabs.eolent.web.incoming.IncomingVerification
import com.eolentislabs.eolent.web.incoming.IncomingWebhookEndpoint
import com.eolentislabs.eolent.web.incoming.NeutralInboundMailAdapter
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.UUID

/** Tenant A of the fixtures: the one tenant the inbound mail endpoints are registered to. */
private val TENANT_A = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")

/**
 * What the hub's `inboundMail` and `inboundMailBasic` categories need of the sample (`spec/mail.md` section 7): the neutral
 * message arrives at `/hooks/inbound-mail` (Standard Webhooks, the secret of the incoming webhook) and at
 * `/hooks/inbound-mail-basic` (HTTP Basic, user `conformance`, the password of `EOLENT_INBOUND_MAIL_BASIC_SECRET`, a test
 * value written into tenant A's secret setting at start). Each new message creates one widget named after its subject, which
 * tenant A finds in the widgets list.
 */
@Configuration(proxyBeanMethods = false)
class InboundMailConformance {
    @Bean
    fun widgetFromInboundMail(widgets: WidgetsController): InboundMailHandler =
        InboundMailHandler { message, outbox -> widgets.add(outbox, message.subject) }

    @Bean
    fun inboundMailSigned(handlers: List<InboundMailHandler>): IncomingWebhookEndpoint =
        InboundMail.endpoint(
            name = "conformance-inbound-mail",
            path = "/hooks/inbound-mail",
            tenant = IncomingTenant.Bound(TENANT_A),
            verification = IncomingVerification.StandardWebhooks,
            secretSetting = "Widgets.Hooks.Secret",
            adapter = NeutralInboundMailAdapter(),
            handlers = handlers,
        )

    @Bean
    fun inboundMailBasic(handlers: List<InboundMailHandler>): IncomingWebhookEndpoint =
        InboundMail.endpoint(
            name = "conformance-inbound-mail-basic",
            path = "/hooks/inbound-mail-basic",
            tenant = IncomingTenant.Bound(TENANT_A),
            verification = IncomingVerification.Basic("conformance"),
            secretSetting = "Widgets.Hooks.InboundMailBasic",
            adapter = NeutralInboundMailAdapter(),
            handlers = handlers,
        )

    @Bean
    fun inboundMailBasicSecretSeed(
        settings: Settings,
        @Value("\${EOLENT_INBOUND_MAIL_BASIC_SECRET:}") secret: String,
        // The export of the API description (--eolent.openapi.export) runs without a database: nothing is seeded.
        @Value("\${eolent.openapi.export:}") export: String,
    ): InitializingBean =
        InitializingBean {
            if (secret.isNotBlank() && export.isBlank()) {
                settings.set("Widgets.Hooks.InboundMailBasic", SettingLevel.TENANT, ManifestValue.Text(secret), SettingContext(TENANT_A))
            }
        }
}
