package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.mail.UnavailableMailSender
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean

/**
 * The [MailSender] of an application without the mail module: it validates the message and queues nothing, so a module that
 * sends mail runs (and says [com.eolentislabs.eolent.kernel.mail.MailQueueResult.NOT_AVAILABLE]) where no one installed the
 * module (hub ADR 0027, ADR 0023). It is ordered after the mail module's configuration, which provides the real one.
 */
@AutoConfiguration(afterName = ["com.eolentislabs.eolent.mail.api.MailAutoConfiguration"])
public class EolentMailFallbackAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(MailSender::class)
    public fun eolentUnavailableMailSender(): MailSender = UnavailableMailSender()
}
