package com.eolentislabs.eolent.load

import java.util.UUID
import kotlin.reflect.KClass

/** The record a create of a load is for. */
public class LoadRecord(
    /** The derived id of the record. A create takes it from `IdGenerator`, which answers it first inside a load, or sets it itself. */
    public val id: UUID,
    /** The legacy identifier of the old row, for a create that stores it (ADR 0009). */
    public val legacyId: String,
) {
    /** Names the record by its new id only: the legacy identifier can hold personal data. */
    override fun toString(): String = id.toString()
}

/**
 * How a load writes one entity; a load program declares each as a bean. A module without a loading operation is loaded by
 * its ordinary create (hub `spec/load.md` section 5.3).
 */
public class LoadWriter<T : Any>(
    /** The manifest name of the module (`sales`). */
    public val module: String,
    /** The manifest entity (`Customer`). */
    public val entity: String,
    /** The JPA class of the entity: the load reads the records it wrote by it. */
    public val recordType: KClass<*>,
    /**
     * The create request: a class whose primary constructor names the fields a mapping can fill, with the names they have
     * in the API. A parameter that is nullable may be left empty.
     */
    public val request: KClass<T>,
    /** The ordinary create use case; returns the id of the new record. */
    public val create: (T, LoadRecord) -> UUID,
    /** The validation of the create request, when the use case does not do it itself. */
    public val validate: ((T) -> Unit)? = null,
    /** For a module that fills a read model from its events: builds it, after the module's entities are loaded (section 6). */
    public val rebuild: (() -> Unit)? = null,
) {
    internal fun createFrom(
        body: Any,
        record: LoadRecord,
    ): UUID {
        @Suppress("UNCHECKED_CAST")
        val typed = body as T
        validate?.invoke(typed)
        return create(typed, record)
    }
}
