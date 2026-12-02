package com.eolentislabs.eolent.kernel.events

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/** Who caused an event: a person, an AI agent acting for a person, or the system itself (hub `spec/events.md` section 3). */
public enum class ActorType(
    /** The value of the `actortype` attribute. */
    public val wireName: String,
) {
    /** A person, a host operator included. */
    USER("user"),

    /** An AI agent; the event also carries the person it acted for. */
    AGENT("agent"),

    /** The system itself: a job, an event handler, a migration. */
    SYSTEM("system"),
    ;

    public companion object {
        /** The actor type of an `actortype` value, or null when it is none. */
        public fun fromWireName(value: String): ActorType? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * The tenant and actor an event is stamped with (hub `spec/events.md` section 3). The rules of the actor attributes hold
 * for every instance: a user has an id, an agent has an id and the user it acts for, and the system has neither.
 */
public data class EventContext(
    /** The current tenant, or null when none is established. */
    val tenantId: UUID?,
    val actorType: ActorType,
    /** The acting person or agent; null for [ActorType.SYSTEM]. */
    val actorId: UUID? = null,
    /** The person an agent acts for; set exactly for [ActorType.AGENT]. */
    val onBehalfOf: UUID? = null,
) {
    init {
        require(actorType == ActorType.SYSTEM || actorId != null) { "A ${actorType.wireName} actor needs an actor id." }
        require(actorType != ActorType.SYSTEM || actorId == null) { "A system actor has no actor id." }
        require((actorType == ActorType.AGENT) == (onBehalfOf != null)) { "Exactly an agent acts on behalf of a user." }
    }

    public companion object {
        /** The context when nothing is established: the system, with no tenant. */
        public val SYSTEM: EventContext = EventContext(null, ActorType.SYSTEM)

        /**
         * The context of [caller] acting in [tenantId]. A host principal is a person: it is a `user` actor, and the audit
         * entry, not the event, marks it as a host. No caller is the system.
         */
        public fun of(
            tenantId: UUID?,
            caller: Caller?,
        ): EventContext =
            when (caller?.kind) {
                null -> EventContext(tenantId, ActorType.SYSTEM)
                PrincipalKind.USER, PrincipalKind.HOST -> EventContext(tenantId, ActorType.USER, caller.id)
                PrincipalKind.AGENT -> EventContext(tenantId, ActorType.AGENT, caller.id, caller.onBehalfOf)
            }
    }
}

/** Supplies the context of the current request or job. */
public fun interface EventContextAccessor {
    public fun current(): EventContext

    public companion object {
        /** Reads the tenant and caller of [TenantContext], which the web layer and jobs bind. */
        public val AMBIENT: EventContextAccessor =
            EventContextAccessor { EventContext.of(TenantContext.currentTenantId, TenantContext.currentCaller) }
    }
}
