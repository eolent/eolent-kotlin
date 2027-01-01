package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.data.SqlVendor
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** An event on its way out, or an accepted message on its way to its handlers. */
internal data class KafkaMessageRow(
    val id: UUID,
    val tenantId: UUID,
    val inbound: Boolean,
    /** The topic of an inbound message; empty for an event on its way out. */
    val topic: String,
    /** The event's id (out), or the claim's hash (in). */
    val messageKey: String,
    val json: String,
    val createdAt: Instant,
)

/**
 * The tables of the Kafka module on PostgreSQL and MySQL. Every read and write of a message or claim names the tenant; the
 * two removals of old rows read across tenants on purpose.
 */
@Suppress("TooManyFunctions")
internal class JdbcKafkaStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) {
    fun insert(row: KafkaMessageRow) {
        jdbc
            .sql(
                "insert into eolent_kafka_message (id, tenant_key, inbound, topic, message_key, message_json, created_at) " +
                    "values (?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(row.id),
                    vendor.uuid(row.tenantId),
                    row.inbound,
                    row.topic,
                    row.messageKey,
                    row.json,
                    at(row.createdAt),
                ),
            ).update()
    }

    fun find(
        id: UUID,
        tenantId: UUID,
    ): KafkaMessageRow? =
        jdbc
            .sql(
                "select inbound, topic, message_key, message_json, created_at from eolent_kafka_message where id = ? and tenant_key = ?",
            ).params(listOf(vendor.uuid(id), vendor.uuid(tenantId)))
            .query { rs, _ ->
                KafkaMessageRow(
                    id,
                    tenantId,
                    rs.getBoolean("inbound"),
                    rs.getString("topic"),
                    rs.getString("message_key"),
                    rs.getString("message_json"),
                    checkNotNull(vendor.instant(rs, "created_at")),
                )
            }.optional()
            .orElse(null)

    /** Whether a message of this key is stored, and whether its last attempt failed (null: none is stored). */
    fun failed(
        tenantId: UUID,
        inbound: Boolean,
        topic: String,
        messageKey: String,
    ): Boolean? =
        jdbc
            .sql(
                "select failed_at from eolent_kafka_message where tenant_key = ? and inbound = ? and topic = ? and message_key = ?",
            ).params(listOf(vendor.uuid(tenantId), inbound, topic, messageKey))
            .query { rs, _ -> vendor.instant(rs, "failed_at") != null }
            .list()
            .firstOrNull()

    fun delete(
        tenantId: UUID,
        inbound: Boolean,
        topic: String,
        messageKey: String,
    ) {
        jdbc
            .sql("delete from eolent_kafka_message where tenant_key = ? and inbound = ? and topic = ? and message_key = ?")
            .params(listOf(vendor.uuid(tenantId), inbound, topic, messageKey))
            .update()
    }

    fun delete(id: UUID) {
        jdbc.sql("delete from eolent_kafka_message where id = ?").params(listOf(vendor.uuid(id))).update()
    }

    fun markFailed(
        id: UUID,
        at: Instant,
    ) {
        jdbc.sql("update eolent_kafka_message set failed_at = ? where id = ?").params(listOf(at(at), vendor.uuid(id))).update()
    }

    fun claimedAt(
        tenantId: UUID,
        topic: String,
        hash: String,
    ): Instant? =
        jdbc
            .sql("select received_at from eolent_kafka_claim where tenant_key = ? and topic = ? and message_hash = ?")
            .params(listOf(vendor.uuid(tenantId), topic, hash))
            .query { rs, _ -> checkNotNull(vendor.instant(rs, "received_at")) }
            .optional()
            .orElse(null)

    fun insertClaim(
        tenantId: UUID,
        topic: String,
        hash: String,
        at: Instant,
    ) {
        jdbc
            .sql("insert into eolent_kafka_claim (tenant_key, topic, message_hash, received_at) values (?, ?, ?, ?)")
            .params(listOf(vendor.uuid(tenantId), topic, hash, at(at)))
            .update()
    }

    /** Takes over a claim older than the window; false when another reader did first. */
    fun renewClaim(
        tenantId: UUID,
        topic: String,
        hash: String,
        was: Instant,
        at: Instant,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_kafka_claim set received_at = ? where tenant_key = ? and topic = ? and message_hash = ? and received_at = ?",
            ).params(listOf(at(at), vendor.uuid(tenantId), topic, hash, at(was)))
            .update() == 1

    /** Removes claims received before [claimsBefore] and messages that failed before [failedBefore]. */
    fun prune(
        claimsBefore: Instant,
        failedBefore: Instant,
    ) {
        jdbc.sql("delete from eolent_kafka_claim where received_at < ?").params(listOf(at(claimsBefore))).update()
        jdbc.sql("delete from eolent_kafka_message where failed_at < ?").params(listOf(at(failedBefore))).update()
    }

    private fun at(instant: Instant): Any? = vendor.instant(instant.truncatedTo(ChronoUnit.MICROS))
}
