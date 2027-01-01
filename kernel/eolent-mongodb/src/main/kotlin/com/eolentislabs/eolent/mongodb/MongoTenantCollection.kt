package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoCollection
import com.mongodb.client.model.IndexOptions
import org.bson.BsonBinary
import org.bson.BsonDocument
import org.bson.BsonDocumentWriter
import org.bson.BsonInt32
import org.bson.Document
import org.bson.UuidRepresentation
import org.bson.codecs.DocumentCodec
import org.bson.codecs.EncoderContext
import org.bson.codecs.configuration.CodecRegistries
import org.bson.conversions.Bson
import java.util.UUID

/** UUIDs in the standard binary form, also in the filters that are written by hand. */
internal val registry =
    CodecRegistries.withUuidRepresentation(MongoClientSettings.getDefaultCodecRegistry(), UuidRepresentation.STANDARD)

private fun Bson.rendered(): BsonDocument = toBsonDocument(BsonDocument::class.java, registry)

private fun binary(id: UUID): BsonBinary = BsonBinary(id, UuidRepresentation.STANDARD)

private const val ID = "_id"

/**
 * The driver's collection is used as one of BsonDocument for what is sent, so every document and condition has passed
 * this class. [source] is asked at each call: the client is made at the first use.
 */
@Suppress("TooManyFunctions")
internal class MongoTenantCollection(
    private val source: () -> MongoCollection<BsonDocument>,
    private val ids: IdGenerator,
) : TenantCollection {
    override fun insert(document: Document): UUID {
        val stored = prepare(document, current())
        source().insertOne(stored)
        return document.get(ID, UUID::class.java)
    }

    override fun insertMany(documents: List<Document>): List<UUID> {
        val tenant = current()
        val stored = documents.map { prepare(it, tenant) }
        if (stored.isNotEmpty()) source().insertMany(stored)
        return documents.map { it.get(ID, UUID::class.java) }
    }

    override fun get(id: UUID): Document? = source().find(byId(id), Document::class.java).first()

    override fun find(
        filter: Bson?,
        sort: Bson?,
        skip: Int,
        limit: Int?,
    ): List<Document> {
        require(skip >= 0 && (limit == null || limit >= 0)) { "skip and limit are not negative." }
        val scoped = scoped(filter)
        val sorted = sort?.rendered()?.also(TenantGuard::noServerCode)
        // The driver takes a limit of 0 as none.
        if (limit == 0) return emptyList()
        var found = source().find(scoped, Document::class.java).skip(skip)
        if (sorted != null) found = found.sort(sorted)
        if (limit != null) found = found.limit(limit)
        return found.toList()
    }

    override fun count(filter: Bson?): Long = scoped(filter).let { source().countDocuments(it) }

    override fun replace(document: Document): Boolean {
        val id = requireNotNull(document[ID] as? UUID) { "A replacement needs the _id of the document it replaces." }
        val stored = prepare(document, current())
        return source().replaceOne(byId(id), stored).matchedCount > 0
    }

    override fun updateOne(
        filter: Bson,
        update: Bson,
    ): Long = source().updateOne(scoped(filter), checked(update)).matchedCount

    override fun updateMany(
        filter: Bson,
        update: Bson,
    ): Long = source().updateMany(scoped(filter), checked(update)).matchedCount

    override fun delete(id: UUID): Boolean = byId(id).let { source().deleteOne(it).deletedCount > 0 }

    override fun deleteMany(filter: Bson): Long = scoped(filter).let { source().deleteMany(it).deletedCount }

    override fun aggregate(stages: List<Bson>): List<Document> {
        val own = BsonDocument("\$match", BsonDocument(TENANT_FIELD, binary(current())))
        val theirs = stages.map { it.rendered().clone() }
        TenantGuard.pipeline(theirs)
        return source().aggregate(listOf(own) + theirs, Document::class.java).toList()
    }

    override fun createIndex(
        keys: Bson,
        unique: Boolean,
        name: String?,
    ) {
        current()
        val all = BsonDocument(TENANT_FIELD, BsonInt32(1))
        keys.rendered().forEach { (key, value) -> if (key != TENANT_FIELD) all[key] = value }
        val options = IndexOptions().unique(unique)
        if (name != null) options.name(name)
        source().createIndex(all, options)
    }

    private fun current(): UUID = TenantContext.requireTenantId()

    // The tenant's condition and the caller's are two parts of $and, so nothing the caller writes can widen it.
    private fun scoped(filter: Bson?): BsonDocument {
        val own = BsonDocument(TENANT_FIELD, binary(current()))
        if (filter == null) return own
        val theirs = filter.rendered()
        TenantGuard.noServerCode(theirs)
        return BsonDocument("\$and", org.bson.BsonArray(listOf(own, theirs)))
    }

    private fun byId(id: UUID): BsonDocument = BsonDocument(TENANT_FIELD, binary(current())).append(ID, binary(id))

    private fun checked(update: Bson): BsonDocument = update.rendered().also(TenantGuard::update)

    // Checks the document, gives it its tenant and id, and returns what is sent.
    private fun prepare(
        document: Document,
        tenant: UUID,
    ): BsonDocument {
        val given = document[TENANT_FIELD]
        if (given != null && given != tenant) throw TenantCollectionRefusedException("The document belongs to another tenant.")
        val id = document[ID] ?: ids.next()
        if (id !is UUID) throw TenantCollectionRefusedException("The _id of a document is a UUID.")
        document[TENANT_FIELD] = tenant
        document[ID] = id
        val stored = BsonDocument()
        DocumentCodec(registry).encode(BsonDocumentWriter(stored), document, EncoderContext.builder().build())
        return stored
    }
}
