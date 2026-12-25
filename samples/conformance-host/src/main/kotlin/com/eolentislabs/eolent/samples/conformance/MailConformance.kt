package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

/** The body of the test-only operation (hub `spec/mail.md` section 6). */
data class QueueMailRequest(
    val to: List<String>? = null,
    val subject: String? = null,
    val text: String? = null,
    val key: String? = null,
    val rollback: Boolean = false,
)

/**
 * What the hub's `mail` category needs of the sample (`spec/mail.md` section 6): a test-only operation outside `/api/` that
 * queues a message through the mail sender in a unit of work, as a module would, or abandons the unit of work when the body
 * says `"rollback": true`. It needs a signed-in tenant principal and takes no sender (the `From` is the settings'), and the
 * host refuses to start with it under a production profile. It exists only when `EOLENT_MAIL_SMTP_PORT` is set.
 */
@RestController
@ConditionalOnProperty("EOLENT_MAIL_SMTP_PORT")
class MailConformanceController(
    private val sender: MailSender,
    private val unitOfWork: UnitOfWork,
    environment: Environment,
) {
    init {
        check(!environment.acceptsProfiles(Profiles.of("production", "prod"))) {
            "The conformance mail operation is a test-only operation: a production host does not start with it."
        }
    }

    @PostMapping("/conformance/mail")
    fun queue(
        @RequestBody body: QueueMailRequest,
    ): ResponseEntity<Void> {
        val caller = TenantContext.currentCaller ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tenantId = caller.tenantId ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        val message = MailMessage(body.key.orEmpty(), body.to.orEmpty(), body.subject.orEmpty(), body.text.orEmpty())
        try {
            TenantContext.run(tenantId, caller) {
                unitOfWork.run {
                    sender.queue(message)
                    // An abandoned unit of work: the message was queued in it and nothing of it survives.
                    if (body.rollback) throw AbandonedUnitOfWork()
                }
            }
        } catch (_: AbandonedUnitOfWork) {
            // Rolled back as asked; the answer is still 202.
        }
        return ResponseEntity.accepted().build()
    }

    // Thrown to roll the unit of work back.
    private class AbandonedUnitOfWork : RuntimeException()
}

/**
 * Points the mail relay at the suite's mail catcher when `EOLENT_MAIL_SMTP_PORT` is set (written into the global settings at
 * start: the sample's seed, never a production path), with the sender address the fixtures name.
 */
@Configuration(proxyBeanMethods = false)
class MailConformanceSeed {
    @Bean
    fun mailRelaySeed(
        settings: Settings,
        @Value("\${EOLENT_MAIL_SMTP_PORT:}") port: String,
        @Value("\${eolent.openapi.export:}") export: String,
    ): InitializingBean =
        InitializingBean {
            val smtpPort = port.toLongOrNull()
            if (smtpPort != null && export.isBlank()) {
                val global = SettingContext(null)
                settings.set("Mail.Smtp.Host", SettingLevel.GLOBAL, ManifestValue.Text("127.0.0.1"), global)
                settings.set("Mail.Smtp.Port", SettingLevel.GLOBAL, ManifestValue.Integer(smtpPort), global)
                settings.set("Mail.Smtp.Security", SettingLevel.GLOBAL, ManifestValue.Text("none"), global)
                settings.set("Mail.Sender.Address", SettingLevel.GLOBAL, ManifestValue.Text("noreply@example.test"), global)
            }
        }
}
