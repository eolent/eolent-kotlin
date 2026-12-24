package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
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
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Everyone role in the roles API (hub ADR 0038, conformance case 3), on a real database. */
@SpringBootTest(classes = [EveryoneTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class EveryoneRolesApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val fixtures = EveryoneFixtures(jdbc, dataSource)
        private val everyonePath = "/api/v1/roles/${Role.EVERYONE_ID}"
        private val patch = MediaType.parseMediaType("application/merge-patch+json")

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            fixtures.clear()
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
            ifMatch: String? = null,
            contentType: MediaType = MediaType.APPLICATION_JSON,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers {
                        it.setBearerAuth(tokens.issue(ADMIN))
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

        private fun everyone(): JsonNode = call("GET", everyonePath).body!!

        private fun page(query: String): JsonNode = call("GET", "/api/v1/roles?$query").body!!

        private fun names(page: JsonNode): List<String> =
            (0 until page.get("items").size()).map {
                page
                    .get("items")
                    .get(it)
                    .get("name")
                    .stringValue()
            }

        @Test
        fun `the roles list shows Everyone as a read-only system role with its permissions`() {
            val all = call("GET", "/api/v1/roles").body!!.get("items")
            val role = (0 until all.size()).map { all.get(it) }.single { it.get("isEveryone").booleanValue() }
            assertEquals(Role.EVERYONE_ID.toString(), role.get("id").stringValue())
            assertEquals("Everyone", role.get("name").stringValue())
            assertFalse(role.get("isAdministrator").booleanValue())
            assertEquals(listOf("Identity.People.Read"), role.get("permissions").texts())
            // The other roles say they are not Everyone.
            assertEquals(1, (0 until all.size()).count { all.get(it).get("isEveryone").booleanValue() })
            assertEquals(everyone().get("version"), role.get("version"))
        }

        @Test
        fun `one role is read by its id`() {
            val answer = call("GET", everyonePath)
            assertEquals(200, answer.status)
            assertTrue(answer.etag!!.startsWith("\"everyone-"))
            assertEquals(listOf("Identity.People.Read"), answer.body!!.get("permissions").texts())
        }

        @Test
        fun `case 3 - Everyone cannot be edited, granted to, deleted, assigned or taken away`() {
            val etag = call("GET", everyonePath).etag
            assertEquals("Identity.Roles.SystemRole", call("PATCH", everyonePath, mapOf("name" to "x"), etag, patch).code)
            assertEquals("Identity.Roles.SystemRole", call("DELETE", everyonePath).code)
            assertEquals(
                "Identity.Roles.SystemRole",
                call("POST", "$everyonePath/grants", mapOf("permissions" to listOf("Identity.Users.Read"))).code,
            )
            assertEquals("Identity.Roles.SystemRole", call("DELETE", "$everyonePath/grants/Identity.People.Read").code)
            // A stale If-Match is refused first, as for any role.
            assertEquals(412, call("PATCH", everyonePath, mapOf("name" to "x"), "\"stale\"", patch).status)
            val user = fixtures.user()
            assertEquals("Identity.Roles.SystemRole", call("PUT", "/api/v1/users/${user.id}/roles/${Role.EVERYONE_ID}").code)
            assertEquals("Identity.Roles.SystemRole", call("DELETE", "/api/v1/users/${user.id}/roles/${Role.EVERYONE_ID}").code)
            // Nothing was written: the role is not stored.
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from eolent_identity_role where normalized_name = 'everyone'", Int::class.java),
            )
            assertEquals(listOf("Identity.People.Read"), everyone().get("permissions").texts())
            // An unknown user is still a 404 before the role is looked at.
            assertEquals(404, call("PUT", "/api/v1/users/${UUID.randomUUID()}/roles/${Role.EVERYONE_ID}").status)
        }

        @Test
        fun `a new role cannot take the name Everyone`() {
            assertEquals("Identity.Roles.NameTaken", call("POST", "/api/v1/roles", mapOf("name" to "everyone")).code)
            val other = call("POST", "/api/v1/roles", mapOf("name" to "Staff")).body!!.get("id").stringValue()
            val etag = call("GET", "/api/v1/roles/$other").etag
            assertEquals("Identity.Roles.NameTaken", call("PATCH", "/api/v1/roles/$other", mapOf("name" to "EVERYONE"), etag, patch).code)
        }

        @Test
        fun `Everyone is listed first when ascending and last when descending, and pages carry it exactly once`() {
            for (name in listOf("Alpha", "Beta")) call("POST", "/api/v1/roles", mapOf("name" to name))
            val stored = jdbc.queryForObject("select count(*) from eolent_identity_role", Int::class.java)!!
            val total = stored + 1
            for (sort in listOf("createdAt", "-createdAt")) {
                for (limit in 1..total + 1) {
                    val seen = mutableListOf<String>()
                    var cursor: String? = null
                    var pages = 0
                    do {
                        val body = page("sort=$sort&limit=$limit${cursor?.let { "&cursor=$it" }.orEmpty()}")
                        assertTrue(body.get("items").size() <= limit)
                        seen += names(body)
                        cursor = body.get("nextCursor")?.takeIf { !it.isNull }?.stringValue()
                        pages++
                    } while (cursor != null && pages < 20)
                    assertEquals(total, seen.size, "sort=$sort limit=$limit: $seen")
                    assertEquals(seen.size, seen.toSet().size, "sort=$sort limit=$limit: $seen")
                    assertEquals("Everyone", if (sort == "createdAt") seen.first() else seen.last(), "sort=$sort limit=$limit: $seen")
                }
            }
            assertEquals(total, page("includeTotal=true").get("totalCount").intValue())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
