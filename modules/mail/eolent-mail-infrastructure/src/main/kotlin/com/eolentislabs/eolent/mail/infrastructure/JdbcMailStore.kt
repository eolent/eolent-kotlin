package com.eolentislabs.eolent.mail.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.mail.application.MailStatus
import com.eolentislabs.eolent.mail.application.MailStore
import com.eolentislabs.eolent.mail.application.StoredMail
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The message table on PostgreSQL and MySQL. Tenant and host messages share it under a tenant key (the nil UUID for the
 * host), and the dispatcher reads across tenants on purpose. Adding a message joins the caller's transaction (the
 * [JdbcClient] uses the transaction of the data source); an attempt is held and ended by conditional updates on the
 * row's status and attempts, like a job's run.
 */
public class JdbcMailStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : MailStore {
    private val json = JsonMapper.builder().build()

    override fun add(
        mail: StoredMail,
        createdAt: Instant,
    ): Boolean {
        val insert =
            when (vendor) {
                SqlVendor.POSTGRESQL -> {
                    "insert into $TABLE ($ADD_COLUMNS) values ($ADD_VALUES) on conflict (tenant_key, message_key) do nothing"
                }

                SqlVendor.MYSQL -> {
                    "insert ignore into $TABLE ($ADD_COLUMNS) values ($ADD_VALUES)"
                }
            }
        val added =
            jdbc
                .sql(insert)
                .params(
                    listOf(
                        vendor.uuid(mail.id),
                        vendor.uuid(mail.tenantKey),
                        mail.key,
                        json.writeValueAsString(mail.recipients.orEmpty()),
                        mail.subject,
                        mail.text,
                        mail.html,
                        mail.replyTo,
                        MailStatus.PENDING.code,
                        0,
                        mail.recipientCount,
                        vendor.instant(at(createdAt)),
                        vendor.instant(at(mail.nextAttemptAt)),
                        mail.cc?.takeIf { it.isNotEmpty() }?.let { json.writeValueAsString(it) },
                        mail.bcc?.takeIf { it.isNotEmpty() }?.let { json.writeValueAsString(it) },
                        mail.attachments.size,
                    ),
                ).update() == 1
        if (added) addAttachments(mail)
        return added
    }

    private fun addAttachments(mail: StoredMail) {
        mail.attachments.forEachIndexed { position, file ->
            jdbc
                .sql(
                    "insert into $ATTACHMENTS (message_id, position, file_name, content_type, content) values (?, ?, ?, ?, ?)",
                ).params(listOf(vendor.uuid(mail.id), position, file.name, file.contentType, file.content))
                .update()
        }
    }

    override fun attachments(id: UUID): List<MailAttachment> =
        jdbc
            .sql("select file_name, content_type, content from $ATTACHMENTS where message_id = ? order by position")
            .params(listOf(vendor.uuid(id)))
            .query { rs, _ -> MailAttachment(rs.getString("file_name"), rs.getString("content_type"), rs.getBytes("content")) }
            .list()

    override fun due(
        now: Instant,
        limit: Int,
    ): List<StoredMail> =
        jdbc
            .sql(
                "select $READ_COLUMNS from $TABLE where (status = ? and next_attempt_at <= ?) or (status = ? and held_until <= ?) " +
                    "order by next_attempt_at, id limit ?",
            ).params(listOf(MailStatus.PENDING.code, vendor.instant(at(now)), MailStatus.SENDING.code, vendor.instant(at(now)), limit))
            .query { rs, _ -> read(rs) }
            .list()

    override fun take(
        mail: StoredMail,
        holdUntil: Instant,
    ): Boolean =
        jdbc
            .sql("update $TABLE set status = ?, held_until = ? where id = ? and status = ? and attempts = ?")
            .params(listOf(MailStatus.SENDING.code, vendor.instant(at(holdUntil)), vendor.uuid(mail.id), mail.status.code, mail.attempts))
            .update() == 1

    override fun retryLater(
        mail: StoredMail,
        reason: String,
        next: Instant,
    ): Boolean =
        jdbc
            .sql(
                "update $TABLE set status = ?, attempts = attempts + 1, last_reason = ?, next_attempt_at = ?, held_until = null " +
                    "where id = ? and status = ? and attempts = ?",
            ).params(
                listOf(
                    MailStatus.PENDING.code,
                    reason,
                    vendor.instant(at(next)),
                    vendor.uuid(mail.id),
                    MailStatus.SENDING.code,
                    mail.attempts,
                ),
            ).update() == 1

    override fun end(
        mail: StoredMail,
        status: MailStatus,
        reason: String?,
        ended: Instant,
    ): Boolean {
        val done = endRow(mail, status, reason, ended)
        // The files go with the rest of the content, in the same transaction.
        if (done) jdbc.sql("delete from $ATTACHMENTS where message_id = ?").params(listOf(vendor.uuid(mail.id))).update()
        return done
    }

    private fun endRow(
        mail: StoredMail,
        status: MailStatus,
        reason: String?,
        ended: Instant,
    ): Boolean =
        jdbc
            .sql(
                "update $TABLE set status = ?, attempts = attempts + 1, last_reason = ?, ended_at = ?, held_until = null, " +
                    "recipients = null, cc_recipients = null, bcc_recipients = null, attachment_count = 0, " +
                    "subject = null, body_text = null, body_html = null, reply_to = null " +
                    "where id = ? and status = ? and attempts = ?",
            ).params(
                listOf(
                    status.code,
                    reason,
                    vendor.instant(at(ended)),
                    vendor.uuid(mail.id),
                    MailStatus.SENDING.code,
                    mail.attempts,
                ),
            ).update() == 1

    override fun prune(
        before: Instant,
        batch: Int,
    ): Int {
        // A delete with a limit is not portable: the ids of one batch are read, then deleted.
        val ids =
            jdbc
                .sql(
                    "select id from $TABLE where ended_at is not null and ended_at < ? order by ended_at limit ?",
                ).params(listOf(vendor.instant(at(before)), batch))
                .query { rs, _ -> vendor.uuid(rs, "id")!! }
                .list()
        if (ids.isEmpty()) return 0
        return jdbc
            .sql("delete from $TABLE where id in (${ids.joinToString(",") { "?" }})")
            .params(ids.map { vendor.uuid(it) })
            .update()
    }

    private fun read(rs: ResultSet): StoredMail =
        StoredMail(
            id = vendor.uuid(rs, "id")!!,
            tenantKey = vendor.uuid(rs, "tenant_key")!!,
            key = rs.getString("message_key"),
            recipients = rs.getString("recipients")?.let { json.readValue(it, LIST) },
            subject = rs.getString("subject"),
            text = rs.getString("body_text"),
            html = rs.getString("body_html"),
            replyTo = rs.getString("reply_to"),
            status = MailStatus.of(rs.getString("status")),
            attempts = rs.getInt("attempts"),
            recipientCount = rs.getInt("recipient_count"),
            nextAttemptAt = vendor.instant(rs, "next_attempt_at")!!,
            cc = rs.getString("cc_recipients")?.let { json.readValue(it, LIST) }.orEmpty(),
            bcc = rs.getString("bcc_recipients")?.let { json.readValue(it, LIST) }.orEmpty(),
            attachmentCount = rs.getInt("attachment_count"),
        )

    private fun at(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val TABLE = "eolent_mail_message"
        const val ADD_COLUMNS =
            "id, tenant_key, message_key, recipients, subject, body_text, body_html, reply_to, status, attempts, recipient_count, " +
                "created_at, next_attempt_at, cc_recipients, bcc_recipients, attachment_count"
        const val ADD_VALUES = "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        const val ATTACHMENTS = "eolent_mail_attachment"
        const val READ_COLUMNS =
            "id, tenant_key, message_key, recipients, subject, body_text, body_html, reply_to, status, attempts, " +
                "recipient_count, next_attempt_at, cc_recipients, bcc_recipients, attachment_count"
        val LIST = object : TypeReference<List<String>>() {}
    }
}
