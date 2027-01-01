package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import com.eolentislabs.eolent.web.platform.ReadinessCheck
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoClients
import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import org.bson.BsonBinary
import org.bson.BsonDocument
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import org.testcontainers.mongodb.MongoDBContainer
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The tenant collections on a real server. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TenantCollectionTest {
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(EolentMongoAutoConfiguration::class)
    class Application

    private val server = MongoDBContainer("mongo:8.0")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var collections: TenantCollections

    private val tenantA = UUID.fromString("018f0000-0000-7000-8000-00000000000a")
    private val tenantB = UUID.fromString("018f0000-0000-7000-8000-00000000000b")

    @BeforeAll
    fun start() {
        server.start()
        context =
            SpringApplicationBuilder(Application::class.java)
                .web(org.springframework.boot.WebApplicationType.NONE)
                .run("--eolent.mongodb.uri=${server.connectionString}", "--eolent.mongodb.database=content")
        collections = context.getBean(TenantCollections::class.java)
    }

    @AfterAll
    fun stop() {
        context.close()
        server.stop()
    }

    private fun collection() = collections.collection("tests_" + UUID.randomUUID().toString().replace("-", ""))

    private fun <T> inA(block: () -> T): T = TenantContext.inTenant(tenantA, block)

    private fun <T> inB(block: () -> T): T = TenantContext.inTenant(tenantB, block)

    @Test
    fun `the test kit passes for a tenant collection`() {
        TenantIsolationCheck.run(collections, "tests_kit") { Document("title", "kit") }
    }

    @Test
    fun `another tenant reads, changes and deletes nothing`() {
        val articles = collection()
        val first = Document("title", "first").append("views", 1)
        val ids = inA { articles.insertMany(listOf(first, Document("title", "second").append("views", 2))) }
        assertEquals(tenantA, first[TENANT_FIELD])

        inB {
            val every =
                listOf(
                    Filters.empty(),
                    Filters.eq("_id", ids[0]),
                    Filters.or(Filters.eq(TENANT_FIELD, tenantA), Filters.eq("title", "first")),
                    Filters.gt("views", 0),
                    Filters.nor(Filters.eq("title", "none")),
                )
            for (filter in every) {
                assertEquals(emptyList(), articles.find(filter))
                assertEquals(0, articles.count(filter))
                assertEquals(0, articles.updateOne(filter, Updates.set("title", "taken")))
                assertEquals(0, articles.updateMany(filter, Updates.inc("views", 10)))
                assertEquals(0, articles.deleteMany(filter))
            }
            assertNull(articles.get(ids[0]))
            assertEquals(false, articles.delete(ids[0]))
            assertEquals(false, articles.replace(Document("_id", ids[0]).append("title", "taken")))
            assertEquals(emptyList(), articles.aggregate(listOf(Aggregates.match(Filters.eq(TENANT_FIELD, tenantA)))))
            // A document that says it is A's is not taken over, and one with A's id cannot be inserted beside it.
            assertThrows<TenantCollectionRefusedException> { articles.insert(Document(TENANT_FIELD, tenantA)) }
            assertThrows<TenantCollectionRefusedException> { articles.replace(first) }
            assertThrows<MongoWriteException> { articles.insert(Document("_id", ids[0])) }
        }

        inA {
            val all = articles.find(sort = Sorts.ascending("views"))
            assertEquals(listOf("first", "second"), all.map { it.getString("title") })
            assertEquals(listOf(1, 2), all.map { it.getInteger("views") })
        }
    }

    @Test
    fun `a tenant works with its own documents`() {
        val articles = collection()
        inA {
            val article = Document("title", "one").append("tags", listOf("x", "y"))
            val id = articles.insert(article)
            articles.insert(Document("title", "two").append("tags", listOf("x")))

            assertEquals(1, articles.updateOne(Filters.eq("_id", id), Updates.set("views", 5)))
            assertEquals(true, articles.replace(article.append("title", "changed")))
            assertEquals("changed", articles.get(id)?.getString("title"))
            assertEquals("two", articles.find(sort = Sorts.ascending("title"), skip = 1, limit = 1).single().getString("title"))
            assertEquals(emptyList(), articles.find(limit = 0))
            val tags =
                articles.aggregate(
                    listOf(
                        Aggregates.unwind("\$tags"),
                        Aggregates.group("\$tags", Accumulators.sum("n", 1)),
                        Aggregates.sort(Sorts.ascending("_id")),
                    ),
                )
            assertEquals(listOf(2, 1), tags.map { it.getInteger("n") })
            assertEquals(true, articles.delete(id))
            assertEquals(1, articles.deleteMany(Filters.empty()))
        }
    }

    @Test
    fun `a refused call changes nothing`() {
        val articles = collection()
        inA {
            articles.insert(Document("title", "kept"))
            assertThrows<TenantCollectionRefusedException> { articles.updateMany(Filters.empty(), Updates.set(TENANT_FIELD, tenantB)) }
            assertThrows<TenantCollectionRefusedException> { articles.updateMany(Filters.empty(), Updates.rename("title", TENANT_FIELD)) }
            assertThrows<TenantCollectionRefusedException> { articles.updateMany(Filters.empty(), Updates.unset(TENANT_FIELD)) }
            assertThrows<TenantCollectionRefusedException> { articles.find(Filters.where("true")) }
            assertThrows<TenantCollectionRefusedException> { articles.deleteMany(Filters.where("true")) }
            assertThrows<TenantCollectionRefusedException> { articles.aggregate(listOf(Aggregates.unionWith("other", emptyList()))) }
            assertThrows<TenantCollectionRefusedException> { articles.aggregate(listOf(Aggregates.out("copy"))) }
            assertEquals("kept", articles.find().single().getString("title"))
        }
    }

    @Test
    fun `without a tenant every call fails`() {
        val articles = collection()
        val calls =
            listOf<() -> Any?>(
                { articles.insert(Document()) },
                { articles.insertMany(listOf(Document())) },
                { articles.get(UUID.randomUUID()) },
                { articles.find() },
                { articles.count() },
                { articles.replace(Document("_id", UUID.randomUUID())) },
                { articles.updateOne(Filters.empty(), Updates.set("views", 1)) },
                { articles.updateMany(Filters.empty(), Updates.set("views", 1)) },
                { articles.delete(UUID.randomUUID()) },
                { articles.deleteMany(Filters.empty()) },
                { articles.aggregate(emptyList()) },
                { articles.createIndex(Indexes.ascending("title")) },
            )
        calls.forEach { call -> assertThrows<TenantRequiredException> { val _ = call() } }
    }

    @Test
    fun `a unique index is unique within a tenant`() {
        val articles = collection()
        inA {
            articles.createIndex(Indexes.ascending("title"), unique = true)
            articles.insert(Document("title", "same"))
            assertThrows<MongoWriteException> { articles.insert(Document("title", "same")) }
        }
        inB { articles.insert(Document("title", "same")) }
    }

    @Test
    fun `the stored document has the tenant in the field tenantId`() {
        val id = inA { collections.collection("tests_stored").insert(Document("title", "stored")) }
        MongoClients.create(server.connectionString).use { client ->
            val stored =
                client
                    .getDatabase("content")
                    .getCollection("tests_stored", BsonDocument::class.java)
                    .find()
                    .single()
            val tenant: BsonBinary = stored.getBinary(TENANT_FIELD)
            assertEquals(4, tenant.type.toInt())
            assertEquals(tenantA, tenant.asUuid())
            assertEquals(id, stored.getBinary("_id").asUuid())
        }
    }

    @Test
    fun `a running server is ready`() {
        assertNull(context.getBean(ReadinessCheck::class.java).check())
    }
}
