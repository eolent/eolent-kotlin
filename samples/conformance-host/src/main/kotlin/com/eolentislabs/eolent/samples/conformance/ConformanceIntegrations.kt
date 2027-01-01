package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.web.incoming.IncomingTenant
import com.eolentislabs.eolent.web.incoming.IncomingVerification
import com.eolentislabs.eolent.web.incoming.IncomingWebhookEndpoint
import com.eolentislabs.eolent.web.incoming.IncomingWebhookResponse
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** Tenant A of the fixtures: the one tenant the incoming endpoint is registered to. */
private val ALPHA = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")

/**
 * What the hub's jobs, secretSettings and incomingWebhooks categories need of the sample (conformance-fixtures.json):
 * conformance jobs, and an incoming endpoint registered to tenant A whose secret comes from EOLENT_INCOMING_WEBHOOK_SECRET
 * (a test value, written into tenant A's secret setting at start: the sample's seed, never a production path).
 */
@Configuration(proxyBeanMethods = false)
class ConformanceIntegrations {
    // Makes one audited change in the run's tenant: a widget named after the run.
    @Bean
    fun touchJob(
        widgets: WidgetsController,
        unitOfWork: UnitOfWork,
    ): JobRegistration =
        JobRegistration(
            "Widgets.Jobs.Touch",
            EolentJob { context ->
                unitOfWork.run { widgets.add(it, "job ${context.runId}") }
            },
        )

    // Lasts long enough that a second start finds it in progress.
    @Bean
    fun slowJob(): JobRegistration =
        JobRegistration(
            "Widgets.Jobs.Slow",
            EolentJob { context ->
                repeat(SLOW_STEPS) {
                    context.checkNotCancelled()
                    Thread.sleep(SLOW_STEP_MILLIS)
                }
            },
        )

    @Bean
    fun failJob(): JobRegistration = JobRegistration("Widgets.Jobs.Fail", EolentJob { error("The conformance job fails every attempt.") })

    @Bean
    fun restrictedJob(): JobRegistration = JobRegistration("Widgets.Jobs.Restricted", EolentJob { })

    @Bean
    fun hostTouchJob(): JobRegistration = JobRegistration("Widgets.Jobs.HostTouch", EolentJob { })

    // The scheduled example (workingDays:CZ at 06:00 Prague time): the browser tests of eolent-react pause and resume it.
    @Bean
    fun dailyJob(): JobRegistration = JobRegistration("Widgets.Jobs.Daily", EolentJob { })

    @Bean
    fun conformanceHook(
        widgets: WidgetsController,
        @Value("\${eolent.sample.incoming-registration:alpha}") registration: String,
    ): IncomingWebhookEndpoint =
        IncomingWebhookEndpoint(
            name = "conformance",
            path = "/hooks/conformance/{registration}",
            tenant = IncomingTenant.ByRegistration("registration") { if (it == registration) ALPHA else null },
            verification = IncomingVerification.StandardWebhooks,
            secretSetting = "Widgets.Hooks.Secret",
        ) { notification, outbox ->
            // The tenant is the endpoint's; a tenantId in the body is ignored.
            val marker = JSON.readTree(notification.body).at("/data/marker").asString()
            widgets.add(outbox, marker)
            IncomingWebhookResponse(ACCEPTED)
        }

    @Bean
    fun incomingSecretSeed(
        settings: Settings,
        @Value("\${EOLENT_INCOMING_WEBHOOK_SECRET:}") secret: String,
        // The export of the API description (--eolent.openapi.export) runs without a database: nothing is seeded.
        @Value("\${eolent.openapi.export:}") export: String,
    ): InitializingBean =
        InitializingBean {
            if (secret.isNotBlank() && export.isBlank()) {
                settings.set(
                    "Widgets.Hooks.Secret",
                    SettingLevel.TENANT,
                    ManifestValue.Text(secret),
                    SettingContext(ALPHA),
                )
            }
        }

    /**
     * The largest file of the conformance run (`EOLENT_FILES_MAX_BYTES`, 65536 as the `maxBytes` of the fixtures): the suite
     * sends one of exactly that size and one byte more.
     */
    @Bean
    fun conformanceFileLimit(
        settings: Settings,
        @Value("\${EOLENT_FILES_MAX_BYTES:65536}") limit: String,
        @Value("\${eolent.openapi.export:}") export: String,
    ): InitializingBean =
        InitializingBean {
            val bytes = limit.toLongOrNull()
            if (bytes != null && export.isBlank()) {
                settings.set("Files.Upload.MaxBytes", SettingLevel.GLOBAL, ManifestValue.Integer(bytes))
            }
        }

    /** The longest side of a published picture, the `maxSide` of the fixtures' "public images". */
    @Bean
    fun conformancePublicImageSide(
        settings: Settings,
        @Value("\${EOLENT_FILES_PUBLIC_MAX_SIDE:32}") side: String,
        @Value("\${eolent.openapi.export:}") export: String,
    ): InitializingBean =
        InitializingBean {
            val pixels = side.toLongOrNull()
            if (pixels != null && export.isBlank()) {
                settings.set("Files.Public.MaxSide", SettingLevel.GLOBAL, ManifestValue.Integer(pixels))
            }
        }

    private companion object {
        val JSON: JsonMapper = JsonMapper.builder().build()
        const val SLOW_STEPS = 25
        const val SLOW_STEP_MILLIS = 100L
        const val ACCEPTED = 202
    }
}
