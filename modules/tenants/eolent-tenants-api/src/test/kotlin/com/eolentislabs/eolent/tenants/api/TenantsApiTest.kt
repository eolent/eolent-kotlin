package com.eolentislabs.eolent.tenants.api

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantSeed
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

/** The host operator of the tests: a host administrator, so it holds every host permission. */
private val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f9"))
private val TENANT = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
private val TENANT_USER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT)

/** A module's tenant seed: records the tenant it ran in. */
class RecordingSeed : TenantSeed {
    val tenants: MutableList<UUID?> = java.util.Collections.synchronizedList(mutableListOf())

    override fun ensure() {
        tenants += TenantContext.currentTenantId
    }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class TenantsTestApplication {
    @Bean
    open fun recordingSeed(): RecordingSeed = RecordingSeed()

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> = emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID) = principalId == OPERATOR.id
        }
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...); one container for the whole run. */
object TestDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (image.startsWith("mysql:")) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }
}

/** The tenant operations over HTTP, on a real database (hub spec/tenancy.md section 1, platform.v1.json). */
@SpringBootTest(
    classes = [TenantsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.list.cursor-key=dGVuYW50cyB0ZXN0IGN1cnNvciBrZXkgMDEyMzQ1Njc=",
        "eolent.tenancy.reserved-labels=api,www",
        "eolent.tenants.seed[0].id=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10",
        "eolent.tenants.seed[0].slug=alpha",
        "eolent.tenants.seed[0].name=Alpha",
    ],
)
@AutoConfigureRestTestClient
class TenantsApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val directory: TenantDirectory,
        private val activeTenants: ActiveTenantList,
        private val stores: com.eolentislabs.eolent.tenants.application.TenantStores,
        private val seed: RecordingSeed,
        private val dispatcher: OutboxDispatcher,
    ) {
        private val mapper = JsonMapper.builder().build()

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_tenant where slug <> 'alpha'")
            jdbc.update("delete from eolent_tenant_released_slug")
            jdbc.update("delete from eolent_tenant_pending_administrator")
            jdbc.update("delete from eolent_outbox")
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
            val etag: String?,
            val location: String?,
        )

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = OPERATOR,
            contentType: MediaType = MediaType.APPLICATION_JSON,
            ifMatch: String? = null,
        ): Answer {
            val spec =
                client
                    .method(
                        org.springframework.http.HttpMethod
                            .valueOf(method),
                    ).uri(path)
                    .headers {
                        it.setBearerAuth(tokens.issue(caller))
                        ifMatch?.let { tag -> it.set("If-Match", tag) }
                    }
            val result =
                (if (body != null) spec.contentType(contentType).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return Answer(
                result.status.value(),
                result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree),
                result.responseHeaders.eTag,
                result.responseHeaders.location?.toString(),
            )
        }

        private fun create(
            slug: String,
            name: String = slug.uppercase(),
        ): Answer = call("POST", "/api/v1/tenants", mapOf("slug" to slug, "name" to name))

        private fun code(answer: Answer): String? = answer.body?.get("code")?.stringValue()

        private fun items(answer: Answer): List<Pair<String, String>> =
            answer.body!!.get("errors").elements().map {
                it.get("code").stringValue() to
                    (it.get("pointer") ?: it.get("parameter")).stringValue()
            }

        @Test
        fun `a created tenant is shown, has an ETag, and tenant resolution finds it`() {
            val created = create("gamma", "Gamma")
            assertEquals(201, created.status)
            val id = created.body!!.get("id").stringValue()
            assertEquals("/api/v1/tenants/$id", created.location)
            assertEquals("\"${created.body.get("version").stringValue()}\"", created.etag)
            assertEquals("active", created.body.get("status").stringValue())
            assertTrue(created.body.get("suspendedAt").isNull)
            val got = call("GET", "/api/v1/tenants/$id")
            assertEquals(200, got.status)
            assertEquals(created.etag, got.etag)
            assertEquals(UUID.fromString(id), directory.findBySlug("gamma")?.id)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_outbox where type = 'tenants.tenant.created'", Int::class.java),
            )
        }

        @Test
        fun `the modules' tenant seeds ran in every active tenant at the start, and run in a new tenant from its event`() {
            assertTrue(TENANT in seed.tenants, "the start ran them in the seeded tenant alpha")
            val id = UUID.fromString(create("delta", "Delta").body!!.get("id").stringValue())
            assertTrue(id !in seed.tenants)
            dispatcher.dispatchDue()
            assertTrue(id in seed.tenants, "the creation event ran them in the new tenant")
        }

        @Test
        fun `a slug another tenant has is 409 SlugTaken, with the slug`() {
            create("gamma")
            val again = create("gamma")
            assertEquals(409, again.status)
            assertEquals("Tenants.Tenants.SlugTaken", code(again))
            assertEquals("gamma", again.body!!.get("slug").stringValue())
        }

        @Test
        fun `every invalid property is reported at once, and a reserved label is no slug`() {
            val bad = call("POST", "/api/v1/tenants", mapOf("slug" to "-Bad", "name" to "", "administrator" to mapOf("email" to "nope")))
            assertEquals(400, bad.status)
            assertEquals(
                setOf(
                    "Eolent.Validation.Invalid" to "/slug",
                    "Eolent.Validation.Required" to "/name",
                    "Eolent.Validation.Invalid" to "/administrator/email",
                ),
                items(bad).toSet(),
            )
            assertEquals(listOf("Eolent.Validation.Invalid" to "/slug"), items(create("api")))
        }

        @Test
        fun `a change needs a current If-Match, and a renamed tenant's old slug stays taken for others`() {
            val gamma = create("gamma")
            val id = gamma.body!!.get("id").stringValue()
            val path = "/api/v1/tenants/$id"
            val patch = MediaType.parseMediaType("application/merge-patch+json")
            assertEquals(428, call("PATCH", path, mapOf("slug" to "delta"), contentType = patch).status)
            assertEquals(412, call("PATCH", path, mapOf("slug" to "delta"), contentType = patch, ifMatch = "\"stale\"").status)
            val renamed = call("PATCH", path, mapOf("slug" to "delta"), contentType = patch, ifMatch = gamma.etag)
            assertEquals(200, renamed.status)
            assertEquals("delta", renamed.body!!.get("slug").stringValue())
            assertNotEquals(gamma.etag, renamed.etag)
            assertNull(directory.findBySlug("gamma"))
            val taken = create("gamma")
            assertEquals(409, taken.status, "the slug given up is held for the cooldown")
            val back = call("PATCH", path, mapOf("slug" to "gamma"), contentType = patch, ifMatch = renamed.etag)
            assertEquals(200, back.status, "a tenant may take back a slug it gave up")
            val unchanged =
                call("PATCH", path, mapOf("name" to back.body!!.get("name").stringValue()), contentType = patch, ifMatch = back.etag)
            assertEquals(back.etag, unchanged.etag, "no change, no new version")
        }

        @Test
        fun `suspending and reactivating are idempotent and tenant resolution sees them`() {
            val id = create("gamma").body!!.get("id").stringValue()
            val suspended = call("POST", "/api/v1/tenants/$id/actions/suspend")
            assertEquals(200, suspended.status)
            assertEquals("suspended", suspended.body!!.get("status").stringValue())
            assertNotNull(suspended.body.get("suspendedAt").stringValue())
            assertEquals(TenantStatus.SUSPENDED, directory.findById(UUID.fromString(id))?.status)
            assertEquals(suspended.etag, call("POST", "/api/v1/tenants/$id/actions/suspend").etag)
            val active = call("POST", "/api/v1/tenants/$id/actions/reactivate")
            assertEquals("active", active.body!!.get("status").stringValue())
            assertTrue(active.body.get("suspendedAt").isNull)
            assertEquals(
                listOf("tenants.tenant.created", "tenants.tenant.suspended", "tenants.tenant.reactivated"),
                jdbc.queryForList("select type from eolent_outbox order by created_at, id", String::class.java),
            )
        }

        @Test
        fun `concurrent suspends of one tenant both succeed, and the tenant is suspended once`() {
            val id = create("gamma").body!!.get("id").stringValue()
            val statuses =
                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                    (1..4).map { pool.submit<Int> { call("POST", "/api/v1/tenants/$id/actions/suspend").status } }.map { it.get() }
                }
            assertEquals(listOf(200, 200, 200, 200), statuses)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_outbox where type = 'tenants.tenant.suspended'", Int::class.java),
            )
        }

        @Test
        fun `the active tenants, the targets of perTenant jobs, leave out a suspended one and page through all`() {
            val ids = (1..3).map { create("tenant-$it", "Tenant $it").body!!.get("id").stringValue() }
            call("POST", "/api/v1/tenants/${ids[1]}/actions/suspend")
            val alpha = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"
            assertEquals(setOf(alpha, ids[0], ids[2]), activeTenants.listActive().map { it.toString() }.toSet())
            val paged =
                com.eolentislabs.eolent.tenants.application
                    .ActiveTenants(stores.tenants, pageSize = 1)
            assertEquals(setOf(alpha, ids[0], ids[2]), paged.listActive().map { it.toString() }.toSet())
        }

        @Test
        fun `the list is newest first, filters by status, searches, and pages with a cursor`() {
            val ids = (1..5).map { create("tenant-$it", "Tenant $it").body!!.get("id").stringValue() }
            call("POST", "/api/v1/tenants/${ids[0]}/actions/suspend")
            val first = call("GET", "/api/v1/tenants?limit=2&includeTotal=true")
            assertEquals(200, first.status)
            assertEquals(
                listOf(ids[4], ids[3]),
                first.body!!
                    .get("items")
                    .elements()
                    .map { it.get("id").stringValue() },
            )
            assertEquals(6, first.body.get("totalCount").intValue())
            val cursor = first.body.get("nextCursor").stringValue()
            val second = call("GET", "/api/v1/tenants?limit=2&cursor=$cursor")
            assertEquals(
                listOf(ids[2], ids[1]),
                second.body!!
                    .get("items")
                    .elements()
                    .map { it.get("id").stringValue() },
            )
            val suspended = call("GET", "/api/v1/tenants?filter[status]=suspended")
            assertEquals(
                listOf(ids[0]),
                suspended.body!!
                    .get("items")
                    .elements()
                    .map { it.get("id").stringValue() },
            )
            val search = call("GET", "/api/v1/tenants?q=TENANT-3")
            assertEquals(
                listOf(ids[2]),
                search.body!!
                    .get("items")
                    .elements()
                    .map { it.get("id").stringValue() },
            )
            assertEquals(400, call("GET", "/api/v1/tenants?sort=createdAt").status)
            assertEquals(400, call("GET", "/api/v1/tenants?filter[status]=gone").status)
        }

        @Test
        fun `an unknown or malformed id is 404, and a tenant principal may not manage tenants`() {
            assertEquals(404, call("GET", "/api/v1/tenants/${UUID.randomUUID()}").status)
            assertEquals(404, call("GET", "/api/v1/tenants/not-a-uuid").status)
            assertEquals(403, call("GET", "/api/v1/tenants", caller = TENANT_USER).status)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
