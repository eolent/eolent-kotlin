package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import java.math.BigDecimal
import java.util.UUID
import kotlin.reflect.KClass

/** The record a create of a load is for. */
public class LoadRecord(
    /** The derived id of the record. A create takes it from `IdGenerator`, which answers it first inside a load, or sets it itself. */
    public val id: UUID,
    /** The legacy identifier of the old row, for a create that stores it (ADR 0009). */
    public val legacyId: String,
) {
    internal var mayMark: Set<String> = emptySet()
    internal var mayLeaveOut: Set<String> = emptySet()
    internal var erased: Set<String> = emptySet()
    internal var entities: Set<String> = emptySet()
    internal val marks = mutableListOf<Pair<String, String>>()

    /**
     * Says that the record breaks [rule], the code a create would report, and is written all the same (hub `spec/load.md`
     * section 5.2). Only a rule that the writer names in [LoadWriter.mayMark] can be passed: for any other one the row is
     * rejected with that code.
     */
    public fun mark(
        rule: String,
        field: String? = null,
    ) {
        require(rule.isNotEmpty()) { "A mark names a rule." }
        if (rule !in mayMark) throw LoadRowException(rule, field)
        marks += rule to field.orEmpty()
    }

    /**
     * Leaves the row out: nothing is written, the row is counted as left out and listed with [code], and a later run asks
     * again (hub `spec/load.md` section 5.4). For an old row for which there is nothing to write. It does not return. Only
     * a code that the writer names in [LoadWriter.mayLeaveOut], in a create, leaves the row out: else the row is rejected
     * with that code.
     */
    public fun leaveOut(code: String): Nothing {
        require(code.isNotEmpty()) { "A row is left out by a code." }
        if (code !in mayLeaveOut) throw LoadRowException(code)
        throw LeftOutException(code)
    }

    /**
     * Whether the reference of [field] names a record that was erased here, and was resolved to what the erasure left
     * behind ([LoadWriter.resolvesErased], hub `spec/load.md` section 9.3).
     */
    public fun refersToErased(field: String): Boolean = field in erased

    /**
     * Whether the mapping of this load fills [entity], as a mapping names it (`Module.Entity`). A writer asks it where
     * what is true of its record depends on what else the old system gives.
     */
    public fun loads(entity: String): Boolean = entity in entities

    /** Names the record by its new id only: the legacy identifier can hold personal data. */
    override fun toString(): String = id.toString()
}

/**
 * A field of a request that holds a list (a JSON array of objects, or its text) whose items are kept in another table.
 * `load check` compares the number of items and the sum of each of [numbers] over the records, with what [read] finds
 * stored.
 */
public class LoadPart(
    /** The field of the request (`lines`). */
    public val field: String,
    /** The members of an item that are added up (`quantity`). */
    public val numbers: List<String>,
    /**
     * The stored items of the records with these ids, each as the values of [numbers]. It reads and writes nothing; it runs
     * for the tenant of the check.
     */
    public val read: (List<UUID>) -> Map<UUID, List<Map<String, BigDecimal?>>>,
)

/**
 * How a load writes one entity; a load program declares each as a bean. A module without a loading operation is loaded by
 * its ordinary create (hub `spec/load.md` section 5.4).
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
    /**
     * The codes of the business rules that this writer lets a load pass, marking the record ([LoadRecord.mark]). Empty
     * for an ordinary create, which refuses every row that breaks a rule.
     */
    public val mayMark: List<String> = emptyList(),
    /**
     * The ordinary update use case, for a record that the load made and whose old row changed (section 9.2). It applies the
     * rules and marks like the create. Without it a changed row is listed as `not-updatable`.
     */
    public val update: ((T, LoadRecord) -> Unit)? = null,
    /**
     * The entity's ordinary delete, used for a record whose old row is gone, only with [LoadRequest.deleteGone]. Without it,
     * or when it refuses, the record is kept and listed.
     */
    public val delete: ((UUID) -> Unit)? = null,
    /**
     * Unique values that the module checks in its code and the database does not say. The unique indexes of the database
     * need no rule here.
     */
    public val unique: List<LoadUniqueRule> = emptyList(),
    /** The codes of its module by which this writer's create may leave a row out ([LoadRecord.leaveOut]). */
    public val mayLeaveOut: List<String> = emptyList(),
    /**
     * The reference fields of an issued document that resolve to what an erasure left of the record they name (hub
     * `spec/load.md` section 9.3): the document exists as one issued before the erasure does. Any other reference to an
     * erased record rejects the row.
     */
    public val resolvesErased: List<String> = emptyList(),
    /**
     * How `load check` reads back a value of the request that the record does not hold in a property of the same name, by
     * the name of the field: `deactivated` from a status, a name from the printed copy of a party. It is used where no
     * check of the mapping names the entity (hub `spec/load.md` section 12.2); a field without a property and without an
     * entry here is reported as not compared.
     */
    public val stored: Map<String, (Any) -> Any?> = emptyMap(),
    /** The values of the request that are kept in other tables, such as the lines of a document, which `load check` adds up. */
    public val parts: List<LoadPart> = emptyList(),
    /**
     * How the module stores a text that it does not keep as it is given, by the name of the field: a number without its
     * punctuation, an address in lower case. `load check` applies it to the text of the old row before it compares it with
     * the record's (hub `spec/load.md` section 12.2).
     */
    public val asStored: Map<String, (String) -> String> = emptyMap(),
) {
    // What the request and the writer's own validation say, for a plan, which creates nothing.
    internal fun look(body: Any) {
        @Suppress("UNCHECKED_CAST")
        validate?.invoke(body as T)
    }

    internal fun updateFrom(
        body: Any,
        record: LoadRecord,
    ) {
        @Suppress("UNCHECKED_CAST")
        val typed = body as T
        validate?.let { LoadScope.ordinaryIds { it(typed) } }
        checkNotNull(update).invoke(typed, record)
    }

    internal fun createFrom(
        body: Any,
        record: LoadRecord,
    ): UUID {
        @Suppress("UNCHECKED_CAST")
        val typed = body as T
        validate?.let { LoadScope.ordinaryIds { it(typed) } }
        return create(typed, record)
    }
}
