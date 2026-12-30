package com.eolentislabs.eolent.mail.infrastructure

import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailQueueResult
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.mail.application.HOST_TENANT_KEY
import com.eolentislabs.eolent.mail.application.MailStatus
import com.eolentislabs.eolent.mail.application.MailStore
import com.eolentislabs.eolent.mail.application.StoredMail
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock

/**
 * The kernel's [MailSender] once the mail module is installed: the message is added to the caller's unit of work, in its
 * transaction, so it exists only if that commits (`spec/mail.md` section 3). A key already queued for the tenant (or the
 * host) within the retention queues nothing.
 */
public class JdbcMailSender(
    private val store: MailStore,
    private val ids: IdGenerator,
    private val clock: Clock = Clock.systemUTC(),
) : MailSender {
    override fun queue(message: MailMessage): MailQueueResult {
        message.validate()
        // A load of old data sends nothing (hub spec/load.md section 6).
        if (LoadScope.isActive) return MailQueueResult.QUEUED
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "MailSender.queue joins the caller's unit of work: call it inside UnitOfWork.run."
        }
        val now = clock.instant()
        val queued =
            store.add(
                StoredMail(
                    id = ids.next(),
                    tenantKey = TenantContext.currentTenantId ?: HOST_TENANT_KEY,
                    key = message.key,
                    recipients = message.to.distinctBy { it.lowercase() },
                    subject = message.subject,
                    text = message.text,
                    html = message.html,
                    replyTo = message.replyTo,
                    status = MailStatus.PENDING,
                    attempts = 0,
                    recipientCount = message.envelopeRecipients().size,
                    nextAttemptAt = now,
                    cc = message.cc.distinctBy { it.lowercase() },
                    bcc = message.bcc.distinctBy { it.lowercase() },
                    attachments = message.attachments,
                ),
                now,
            )
        return if (queued) MailQueueResult.QUEUED else MailQueueResult.ALREADY_QUEUED
    }
}
