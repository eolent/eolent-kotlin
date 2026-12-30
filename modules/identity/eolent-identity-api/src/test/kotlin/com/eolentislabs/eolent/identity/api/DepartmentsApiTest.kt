package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.DepartmentNames
import com.eolentislabs.eolent.kernel.access.NamedDepartment
import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.ImportReferences
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val OTHER_TENANT = UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f")
private val PATCH = MediaType.parseMediaType("application/merge-patch+json")

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

/** The departments of a tenant and their members (hub ADR 0034, spec/record-access.md section 5), on a real database. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@AutoConfigureRestTestClient
class DepartmentsApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val membership: DepartmentMembership,
        private val departmentNames: DepartmentNames,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor get() = SqlVendor.of(dataSource)

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
            val etag: String?,
        ) {
            val code: String? get() = body?.get("code")?.stringValue()
        }

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
            caller: Caller = ROLE_MANAGER,
            ifMatch: String? = null,
            contentType: MediaType = MediaType.APPLICATION_JSON,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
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
            )
        }

        private fun create(name: String): Answer = call("POST", "/api/v1/departments", mapOf("name" to name))

        private fun id(answer: Answer): String = answer.body!!.get("id").stringValue()

        private fun inviteUser(email: String): String =
            call("POST", "/api/v1/users", mapOf("email" to email)).body!!.get("id").stringValue()

        private fun memberEmails(department: String): List<String> =
            call("GET", "/api/v1/departments/$department/members")
                .body!!
                .get("items")
                .elements()
                .map { it.get("email").stringValue() }

        @Test
        fun `an import row names an active department of the tenant that the caller may name`() {
            val sales = UUID.fromString(id(create("  Sales  ")))
            val support = UUID.fromString(id(create("Support \u00c1\u017d")))
            val closed = create("Closed")
            assertEquals(
                200,
                call(
                    "PATCH",
                    "/api/v1/departments/${id(closed)}",
                    mapOf("isActive" to false),
                    ifMatch = closed.etag,
                    contentType = PATCH,
                ).status,
            )
            val names = listOf("sales", "support \u00e1\u017e", "closed", "nobody", "suport")

            fun <T> inTenant(
                tenant: UUID,
                block: () -> T,
            ): T = TenantContext.inTenant(tenant, block)

            fun found(
                scope: RecordScope?,
                tenant: UUID = ROLE_MANAGER.tenantId!!,
            ): Set<Any> {
                val reference = ImportReferences.department("Shop.Orders.WriteAll", departmentNames)
                val ask = { reference.find(names).map { it.id }.toSet() }
                return inTenant(tenant) { if (scope == null) ask() else RecordScopes.run(scope, ask) }
            }

            val person = UUID.randomUUID()
            val mine = RecordScope(person, setOf(sales, UUID.fromString(id(closed))))
            val all = RecordScope(person, setOf(sales), setOf("Shop.Orders.WriteAll"))
            assertEquals(setOf<Any>(sales), found(mine))
            assertEquals(setOf<Any>(sales, support), found(all))
            assertEquals(emptySet(), found(RecordScope(person, emptySet(), setOf("Shop.Claims.WriteAll"))))
            assertEquals(emptySet(), found(null))
            // Another tenant sees none of them, whatever it may name.
            assertEquals(emptySet(), found(all, OTHER_TENANT))
            // The names come as a person writes them.
            val written = inTenant(ROLE_MANAGER.tenantId!!) { departmentNames.findActive(listOf("  SALES "), null) }
            assertEquals(listOf(NamedDepartment(sales, "Sales")), written)
        }

        @Test
        fun `a department is created once by name, whatever its case, and a blank name is refused`() {
            val created = create("  Sales  ")
            assertEquals(201, created.status)
            assertEquals("Sales", created.body!!.get("name").stringValue())
            assertTrue(created.body.get("isActive").booleanValue())
            assertEquals("\"${created.body.get("version").stringValue()}\"", created.etag)
            val taken = create("SALES")
            assertEquals(409, taken.status)
            assertEquals("Identity.Departments.NameTaken", taken.code)
            assertEquals("SALES", taken.body!!.get("name").stringValue())
            val blank = call("POST", "/api/v1/departments", mapOf("name" to " "))
            assertEquals(400, blank.status)
            assertEquals(
                listOf("Eolent.Validation.Required" to "/name"),
                blank.body!!
                    .get("errors")
                    .elements()
                    .map { it.get("code").stringValue() to it.get("pointer").stringValue() },
            )
            assertEquals(400, call("POST", "/api/v1/departments", mapOf("name" to "x".repeat(101))).status)
            assertEquals(400, call("POST", "/api/v1/departments", mapOf("other" to "x")).status)
        }

        @Test
        fun `a concurrent create of the same name is a conflict, not a server error`() {
            val pool = Executors.newFixedThreadPool(8)
            try {
                val statuses = pool.invokeAll(List(8) { Callable { create("Race").status } }).map { it.get() }
                assertEquals(1, statuses.count { it == 201 }, statuses.toString())
                assertEquals(7, statuses.count { it == 409 }, statuses.toString())
            } finally {
                pool.shutdown()
            }
        }

        @Test
        fun `departments are listed, read, renamed, deactivated and reactivated with the version`() {
            val first = create("First")
            create("Second")
            val list = call("GET", "/api/v1/departments?includeTotal=true")
            assertEquals(
                listOf("Second", "First"),
                list.body!!
                    .get("items")
                    .elements()
                    .map { it.get("name").stringValue() },
            )
            assertEquals(2, list.body.get("totalCount").intValue())
            val path = "/api/v1/departments/${id(first)}"
            assertEquals("First", call("GET", path).body!!.get("name").stringValue())
            assertEquals(428, call("PATCH", path, mapOf("name" to "x"), contentType = PATCH).status)
            assertEquals(412, call("PATCH", path, mapOf("name" to "x"), ifMatch = "\"stale\"", contentType = PATCH).status)
            val renamed = call("PATCH", path, mapOf("name" to "Primary"), ifMatch = first.etag, contentType = PATCH)
            assertEquals(200, renamed.status)
            assertEquals("Primary", renamed.body!!.get("name").stringValue())
            assertFalse(renamed.etag == first.etag)
            val taken = call("PATCH", path, mapOf("name" to "second"), ifMatch = renamed.etag, contentType = PATCH)
            assertEquals("Identity.Departments.NameTaken", taken.code)
            val off = call("PATCH", path, mapOf("isActive" to false), ifMatch = renamed.etag, contentType = PATCH)
            assertFalse(off.body!!.get("isActive").booleanValue())
            val on = call("PATCH", path, mapOf("isActive" to true), ifMatch = off.etag, contentType = PATCH)
            assertTrue(on.body!!.get("isActive").booleanValue())
            val invalid = call("PATCH", path, mapOf("isActive" to "yes"), ifMatch = on.etag, contentType = PATCH)
            assertEquals(400, invalid.status)
            assertEquals(
                "/isActive",
                invalid.body!!
                    .get("errors")
                    .get(0)
                    .get("pointer")
                    .stringValue(),
            )
            assertEquals(405, call("DELETE", path).status, "a department is never deleted")
        }

        @Test
        fun `a user is made a member once, however often and however concurrently, and taken out again`() {
            val department = id(create("Support"))
            val user = inviteUser("agent@alpha.example")
            val path = "/api/v1/departments/$department/members/$user"
            assertEquals(204, call("PUT", path).status)
            assertEquals(204, call("PUT", path).status)
            val other = inviteUser("other@alpha.example")
            val pool = Executors.newFixedThreadPool(6)
            try {
                val statuses =
                    pool
                        .invokeAll(List(6) { Callable { call("PUT", "/api/v1/departments/$department/members/$other").status } })
                        .map { it.get() }
                assertEquals(List(6) { 204 }, statuses)
            } finally {
                pool.shutdown()
            }
            assertEquals(listOf("agent@alpha.example", "other@alpha.example"), memberEmails(department))
            assertEquals(204, call("DELETE", path).status)
            assertEquals(204, call("DELETE", path).status, "a user that is not a member changes nothing")
            assertEquals(listOf("other@alpha.example"), memberEmails(department))
        }

        @Test
        fun `a member is an existing user of the tenant`() {
            val department = id(create("Finance"))
            assertEquals(404, call("PUT", "/api/v1/departments/$department/members/${UUID.randomUUID()}").status)
            assertEquals(404, call("PUT", "/api/v1/departments/$department/members/not-an-id").status)
            val foreign = UUID.randomUUID()
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, display_name, status, source, issuer, subject, " +
                    "last_seen_at, created_at, updated_at, version) values (?, ?, 'user', 'x@beta.example', null, 'active', 'seed', " +
                    "null, null, null, ?, ?, 'v')",
                vendor.uuid(foreign),
                vendor.uuid(OTHER_TENANT),
                now,
                now,
            )
            assertEquals(404, call("PUT", "/api/v1/departments/$department/members/$foreign").status, "another tenant's user")
        }

        @Test
        fun `me departments lists the active departments of the caller, and a change shows at once`() {
            val sales = id(create("Sales"))
            val support = id(create("Support"))
            assertEquals(emptyList(), call("GET", "/api/v1/me/departments", caller = ADMIN).body!!.get("items").elements())
            assertEquals(204, call("PUT", "/api/v1/departments/$sales/members/${ADMIN.id}").status)
            assertEquals(204, call("PUT", "/api/v1/departments/$support/members/${ADMIN.id}").status)

            fun mine() =
                call("GET", "/api/v1/me/departments", caller = ADMIN)
                    .body!!
                    .get("items")
                    .elements()
                    .map { it.get("name").stringValue() }
            assertEquals(listOf("Sales", "Support"), mine())
            val path = "/api/v1/departments/$support"
            call("PATCH", path, mapOf("isActive" to false), ifMatch = call("GET", path).etag, contentType = PATCH)
            assertEquals(listOf("Sales"), mine(), "an inactive department is not the caller's")
            TenantContext.inTenant(TENANT) {
                assertEquals(setOf(UUID.fromString(sales)), membership.departmentsOf(ADMIN.id))
            }
            assertEquals(204, call("DELETE", "/api/v1/departments/$sales/members/${ADMIN.id}").status)
            TenantContext.inTenant(TENANT) { assertEquals(emptySet(), membership.departmentsOf(ADMIN.id)) }
        }

        @Test
        fun `a department of another tenant is not found, and the name may be used there too`() {
            val foreign = UUID.randomUUID()
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_department (id, tenant_id, name, normalized_name, is_active, created_at, updated_at, " +
                    "version) values (?, ?, 'Legal', 'legal', ?, ?, ?, 'v')",
                vendor.uuid(foreign),
                vendor.uuid(OTHER_TENANT),
                true,
                now,
                now,
            )
            val path = "/api/v1/departments/$foreign"
            assertEquals(404, call("GET", path).status)
            assertEquals(404, call("PATCH", path, mapOf("name" to "x"), ifMatch = "\"v\"", contentType = PATCH).status)
            assertEquals(404, call("GET", "$path/members").status)
            assertEquals(404, call("PUT", "$path/members/${ADMIN.id}").status)
            assertEquals(404, call("DELETE", "$path/members/${ADMIN.id}").status)
            assertEquals(emptyList(), call("GET", "/api/v1/departments").body!!.get("items").elements())
            assertEquals(201, create("Legal").status)
        }

        @Test
        fun `the administrator holds the department permissions, and the changes are in the audit log`() {
            val permissions =
                call("GET", "/api/v1/me/access", caller = ADMIN)
                    .body!!
                    .get("permissions")
                    .elements()
                    .map { it.stringValue() }
            assertTrue(
                listOf("Read", "Create", "Update").all { "Identity.Departments.$it" in permissions },
                permissions.toString(),
            )
            val department = id(create("Audited"))
            call("PUT", "/api/v1/departments/$department/members/${ADMIN.id}")
            dispatcher.dispatchDue()
            val entries =
                call("GET", "/api/v1/audit-logs?filter[resource.id]=$department&sort=occurredAt").body!!.get("items").elements()
            assertEquals(
                listOf("Identity.Department" to "create"),
                entries.map {
                    it.get("resource").get("type").stringValue() to
                        it.get("kind").stringValue()
                },
            )
            val member =
                call("GET", "/api/v1/audit-logs?filter[resource.id]=$department/${ADMIN.id}").body!!.get("items").elements()
            assertEquals(
                listOf("Identity.DepartmentMember" to "create"),
                member.map {
                    it.get("resource").get("type").stringValue() to
                        it.get("kind").stringValue()
                },
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
