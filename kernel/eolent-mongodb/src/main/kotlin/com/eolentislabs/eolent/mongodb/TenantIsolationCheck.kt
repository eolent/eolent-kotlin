package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import com.mongodb.client.model.Filters
import org.bson.Document

/**
 * The test kit (hub `spec/mongodb.md` section 6): proves on a real database that a second tenant cannot read, change or
 * delete the first one's documents, and that nothing works without a tenant. Call it from a test of your application with
 * your own collection and document: `TenantIsolationCheck.run(collections, "cms_articles") { Document("title", "t") }`.
 * It uses two random tenants and removes what it wrote. Call it outside a tenant scope.
 */
public object TenantIsolationCheck {
    /** Runs the checks. Throws [IllegalStateException] naming every check that failed. */
    public fun run(
        collections: TenantCollections,
        collectionName: String,
        newDocument: () -> Document,
    ) {
        val collection = collections.collection(collectionName)
        val ids = UuidV7Generator()
        val first = ids.next()
        val second = ids.next()
        val failures = mutableListOf<String>()

        fun expect(
            ok: Boolean,
            failure: String,
        ) {
            if (!ok) failures += failure
        }

        try {
            collection.count()
            failures += "a read without a tenant worked"
        } catch (_: TenantRequiredException) {
            // Expected.
        }
        val id = TenantContext.inTenant(first) { collection.insert(newDocument()) }
        try {
            TenantContext.inTenant(second) {
                val widened = Filters.or(Filters.eq("_id", id), Filters.eq(TENANT_FIELD, first))
                expect(collection.get(id) == null, "another tenant read the document by its id")
                expect(collection.find(widened).isEmpty(), "another tenant found the document with a filter that names it")
                expect(collection.count(widened) == 0L, "another tenant counted the document")
                expect(collection.aggregate(emptyList()).isEmpty(), "another tenant aggregated the document")
                expect(collection.deleteMany(widened) == 0L, "another tenant deleted the document with a filter")
                expect(!collection.delete(id), "another tenant deleted the document by its id")
                expect(!collection.replace(newDocument().append("_id", id)), "another tenant replaced the document")
            }
            TenantContext.inTenant(first) {
                expect(collection.get(id)?.get(TENANT_FIELD) == first, "the document did not stay as it was in its own tenant")
            }
        } finally {
            TenantContext.inTenant(first) { collection.delete(id) }
        }
        check(failures.isEmpty()) { "The collection $collectionName does not keep tenants apart: ${failures.joinToString("; ")}." }
    }
}
