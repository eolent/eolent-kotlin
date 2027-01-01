package com.eolentislabs.eolent.mongodb

import org.bson.Document
import org.bson.conversions.Bson
import java.util.UUID

/** The field that holds the tenant of a document. The collection writes it; a document does not. */
public const val TENANT_FIELD: String = "tenantId"

/** The tenant collections of the application's database: the one way a module reaches MongoDB (hub `spec/mongodb.md` section 2). */
public interface TenantCollections {
    /** The collection [name]; begin it with the module's name and an underscore. */
    public fun collection(name: String): TenantCollection
}

/** A call that a tenant collection refuses because it could read or write outside the current tenant. Nothing was sent. */
public class TenantCollectionRefusedException(
    message: String,
) : IllegalStateException(message)

/**
 * A collection in which every call is limited to the current tenant ([com.eolentislabs.eolent.kernel.tenancy.TenantContext]).
 * Filters, sorts, updates and stages are written with the driver's builders (`Filters`, `Sorts`, `Updates`, `Aggregates`);
 * the condition on the tenant is added here. Without a tenant every call throws
 * [com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException]; a call that could reach outside the tenant throws
 * [TenantCollectionRefusedException]. It writes no audit entries, has no soft delete and publishes no events.
 *
 * A document's id is a UUID in `_id`.
 */
@Suppress("TooManyFunctions") // one function per operation of the contract
public interface TenantCollection {
    /** Inserts a document: sets its `tenantId` and, when it has none, its `_id`. The id. */
    public fun insert(document: Document): UUID

    /** Inserts documents. All are checked before the first is written. Their ids. */
    public fun insertMany(documents: List<Document>): List<UUID>

    /** The document with the id, or null. */
    public fun get(id: UUID): Document?

    /** The documents that match, all of them when [limit] is null. */
    public fun find(
        filter: Bson? = null,
        sort: Bson? = null,
        skip: Int = 0,
        limit: Int? = null,
    ): List<Document>

    /** How many documents match. */
    public fun count(filter: Bson? = null): Long

    /** Replaces the document with the same `_id`. False when the tenant has no such document. */
    public fun replace(document: Document): Boolean

    /** Updates the first document that matches. The number matched. */
    public fun updateOne(
        filter: Bson,
        update: Bson,
    ): Long

    /** Updates every document that matches. The number matched. */
    public fun updateMany(
        filter: Bson,
        update: Bson,
    ): Long

    /** Deletes the document with the id. False when the tenant has no such document. */
    public fun delete(id: UUID): Boolean

    /** Deletes every document that matches. The number deleted. */
    public fun deleteMany(filter: Bson): Long

    /** Runs stages over the tenant's documents. Only the stages of `spec/mongodb.md` section 2 are allowed. */
    public fun aggregate(stages: List<Bson>): List<Document>

    /** Creates an index with `tenantId` as its first key, so a unique index is unique within a tenant. */
    public fun createIndex(
        keys: Bson,
        unique: Boolean = false,
        name: String? = null,
    )
}
