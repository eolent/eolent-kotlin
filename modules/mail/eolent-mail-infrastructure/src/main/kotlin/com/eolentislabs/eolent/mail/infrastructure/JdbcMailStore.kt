package com.eolentislabs.eolent.mail.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.mail.application.MailStatus
import com.eolentislabs.eolent.mail.application.MailStore
import com.eolentislabs.eolent.mail.application.StoredMail
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit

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
        return jdbc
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
                ),
            ).update() == 1
    }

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
    ): Boolean =
        jdbc
            .sql(
                "update $TABLE set status = ?, attempts = attempts + 1, last_reason = ?, ended_at = ?, held_until = null, " +
                    "recipients = null, subject = null, body_text = null, body_html = null, reply_to = null " +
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
        )

    private fun at(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val TABLE = "eolent_mail_message"
        const val ADD_COLUMNS =
            "id, tenant_key, message_key, recipients, subject, body_text, body_html, reply_to, status, attempts, recipient_count, " +
                "created_at, next_attempt_at"
        const val ADD_VALUES = "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?"
        const val READ_COLUMNS =
            "id, tenant_key, message_key, recipients, subject, body_text, body_html, reply_to, status, attempts, " +
                "recipient_count, next_attempt_at"
        val LIST = object : TypeReference<List<String>>() {}
    }
}
