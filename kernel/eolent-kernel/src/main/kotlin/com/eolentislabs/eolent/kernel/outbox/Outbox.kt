package com.eolentislabs.eolent.kernel.outbox

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.loading.LoadScope
import java.util.UUID

/**
 * Collects the events of one unit of work. The data layer writes them in the same transaction as the change (hub
 * `spec/events.md` section 5), so either both are committed or neither is, and they are delivered after the commit.
 */
public interface Outbox {
    /** The events recorded in this unit of work and not yet saved. */
    public val pending: List<EventEnvelope>

    /** The events whose envelope is built when the save has computed their values ([publishAfterNumbering]). */
    public val deferred: List<DeferredEvent>

    /** Records an envelope made by [EventEnvelopeFactory]. */
    public fun add(envelope: EventEnvelope)

    /**
     * Creates the envelope of a declared event with the current context and records it.
     *
     * @return the envelope, for tests and logging.
     */
    public fun publish(
        type: String,
        data: Any,
        subject: String? = null,
    ): EventEnvelope

    /**
     * Records an event whose data depends on a value the save computes, such as a document number from a gap-free series.
     * [data] runs after the numbers are taken and before the commit, and the event is saved in the same transaction as
     * the change. The id, tenant, actor and trace are those of the code that records it, whatever is current when the
     * save runs.
     *
     * @return the id the event will have.
     * @throws com.eolentislabs.eolent.kernel.events.InvalidEventException no installed module publishes [type].
     */
    public fun publishAfterNumbering(
        type: String,
        subject: String? = null,
        data: () -> Any,
    ): UUID

    /**
     * Records [envelope], whose data depends on a value the save computes: [finish] gives the envelope to save once the
     * numbers are taken, with the same id and type. The audit entry of a numbered record uses it.
     */
    public fun addAfterNumbering(
        envelope: EventEnvelope,
        finish: (EventEnvelope) -> EventEnvelope,
    ): Unit = throw UnsupportedOperationException("This outbox cannot record an event finished after numbering.")

    /** Forgets the recorded events: the unit of work was saved or abandoned. */
    public fun clear()
}

/** An event recorded with [Outbox.publishAfterNumbering]: its id is known now, and the data layer [build]s it once. */
public class DeferredEvent(
    public val id: UUID,
    public val type: String,
    public val build: () -> EventEnvelope,
)

/** The [Outbox] of one unit of work. Not thread-safe: a unit of work runs on one thread. */
public class OutboxCollector(
    private val factory: EventEnvelopeFactory,
    private val ids: IdGenerator,
) : Outbox {
    private val recorded = mutableListOf<EventEnvelope>()
    private val later = mutableListOf<DeferredEvent>()

    override val pending: List<EventEnvelope> get() = recorded.toList()

    override val deferred: List<DeferredEvent> get() = later.toList()

    override fun add(envelope: EventEnvelope) {
        recorded += envelope
    }

    override fun publish(
        type: String,
        data: Any,
        subject: String?,
    ): EventEnvelope = factory.create(type, data, subject).also { recorded += it }

    override fun publishAfterNumbering(
        type: String,
        subject: String?,
        data: () -> Any,
    ): UUID {
        // The type is checked now, where the mistake is made, not when the save runs.
        factory.requirePublished(type)
        val id = LoadScope.ordinaryIds(ids::next)
        val context = factory.currentContext()
        val trace = factory.currentTrace()
        later += DeferredEvent(id, type) { factory.create(type, data(), subject, id, context, trace) }
        return id
    }

    override fun addAfterNumbering(
        envelope: EventEnvelope,
        finish: (EventEnvelope) -> EventEnvelope,
    ) {
        later += DeferredEvent(envelope.id, envelope.type) { finish(envelope) }
    }

    override fun clear() {
        recorded.clear()
        later.clear()
    }
}
