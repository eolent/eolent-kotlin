package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Clock
import java.util.UUID

internal const val SEND_JOB = "Kafka.Messages.Send"

/**
 * The Kafka sink of the outbox: each chosen event of a tenant becomes a stored message and an entry of
 * `Kafka.Messages.Send`, saved together, so a slow or absent broker never holds up the outbox.
 */
internal class KafkaSubscriber(
    private val properties: KafkaProperties,
    private val store: JdbcKafkaStore,
    private val unitOfWork: UnitOfWork,
    private val entries: JobEntries,
    private val ids: IdGenerator,
    private val clock: Clock,
) : EventSubscriber {
    override val eventTypes: Set<String> = if (properties.writes) setOf(EventSubscriber.ALL_TYPES) else emptySet()

    @Suppress("TooGenericExceptionCaught") // A unique violation comes in more than one type; anything else is thrown on.
    override fun handle(envelope: EventEnvelope) {
        val tenantId = envelope.context.tenantId ?: return
        if (!properties.chooses(envelope.type) || isOfLoad(envelope)) return
        val key = envelope.id.toString()
        try {
            unitOfWork.run {
                if (store.failed(tenantId, false, "", key) == null) {
                    val row = KafkaMessageRow(ids.next(), tenantId, false, "", key, envelope.toJson(), clock.instant())
                    store.insert(row)
                    entries.add(SEND_JOB, row.id.toString())
                }
            }
        } catch (failure: RuntimeException) {
            // Another instance handled the same outbox message at the same time: its row and entry are the same.
            if (!isUniqueViolation(failure)) throw failure
        }
    }

    // The audit events of a load are not sent out (spec/load.md section 6): their actor names the load.
    private fun isOfLoad(envelope: EventEnvelope): Boolean =
        envelope.type.startsWith("audit.") && envelope.data
            .get("actor")
            ?.get("x-component")
            ?.asString("") == "load"
}

/**
 * The code of a queued job of the module: one entry handles one stored message and removes it. When the last attempt
 * fails, the row is marked so that it is removed once ended runs are.
 */
internal class StoredMessageJob(
    private val store: JdbcKafkaStore,
    private val maxAttempts: Int,
    private val clock: Clock,
    private val work: (KafkaMessageRow, JobContext) -> Unit,
) : EolentJob {
    @Suppress("TooGenericExceptionCaught")
    override fun run(context: JobContext) {
        val id = UUID.fromString(checkNotNull(context.key) { "${context.jobName} is a queued job: it runs one entry, which has a key." })
        val row = store.find(id, checkNotNull(context.tenantId ?: TenantContext.currentTenantId)) ?: return
        try {
            work(row, context)
        } catch (failure: Exception) {
            if (context.attempt >= maxAttempts) store.markFailed(id, clock.instant())
            throw failure
        }
        store.delete(id)
    }
}

/** Writes the stored event of an entry of `Kafka.Messages.Send`. A repeat writes it again, with the same event id. */
internal fun sendStored(
    properties: KafkaProperties,
    sender: KafkaSender,
): (KafkaMessageRow, JobContext) -> Unit =
    { row, _ ->
        val topic = checkNotNull(properties.topicOut.takeIf { properties.writes }) { "No topic out is configured." }
        val subject = EventEnvelope.fromJson(row.json).subject
        val key = if (subject.isNullOrEmpty()) row.tenantId.toString() else "${row.tenantId}/$subject"
        sender.send(topic, key, row.json.toByteArray())
    }
