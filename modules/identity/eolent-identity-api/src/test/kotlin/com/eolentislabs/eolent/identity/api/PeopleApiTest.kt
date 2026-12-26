package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.web.ModuleDiscovery
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val OTHER_TENANT = UUID.fromString("5d3c2b1a-9f8e-4d7c-8b6a-0e1f2a3b4c5d")

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

/** What the lookup answers, kept apart from the JSON: the display name is null for an unnamed person. */
private data class Row(
    val id: String,
    val name: String?,
)

/**
 * The names-only lookup `GET /api/v1/user-lookup` (hub `spec/permissions.md` section 2, "Picking a person"; plan `people-picker`,
 * conformance cases 1 to 8) on a real database: PostgreSQL or MySQL, whichever `-Peolent.db` names.
 */
@SpringBootTest(classes = [EveryoneTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class PeopleApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor by lazy { SqlVendor.of(dataSource) }
        private val fixtures by lazy { EveryoneFixtures(jdbc, dataSource) }

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            fixtures.clear()
        }

        private class Answer(
            val status: Int,
            val body: JsonNode?,
        ) {
            val code: String? get() = body?.get("code")?.stringValue()

            val rows: List<Row>
                get() =
                    checkNotNull(body).get("items").elements().map {
                        Row(it.get("id").stringValue(), it.get("displayName").takeIf { n -> !n.isNull }?.stringValue())
                    }
        }

        private fun get(
            query: String = "",
            caller: Caller = ADMIN,
            search: String? = null,
        ): Answer {
            // The text of q is a URI variable: the client encodes it, and only once.
            val template =
                "/api/v1/user-lookup?" +
                    listOfNotNull(search?.let { "q={q}" }, query.takeIf { it.isNotEmpty() }).joinToString("&")
            val result =
                client
                    .get()
                    .uri(template, *listOfNotNull(search).toTypedArray())
                    .headers { it.setBearerAuth(tokens.issue(caller)) }
                    .exchange()
                    .returnResult(String::class.java)
            return Answer(result.status.value(), result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        /** A person with an exact id, e-mail address and display name, in [tenant], as the rows of invitation and sign-in leave them. */
        private fun person(
            name: String?,
            status: String = "active",
            id: UUID = UUID.randomUUID(),
            email: String = "p-$id@alpha.example",
            tenant: UUID = TENANT,
        ): UUID {
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, display_name, status, source, issuer, subject, " +
                    "created_at, updated_at, version) values (?, ?, 'user', ?, ?, ?, 'seed', null, null, ?, ?, 'v1')",
                vendor.uuid(id),
                vendor.uuid(tenant),
                email,
                name,
                status,
                now,
                now,
            )
            return id
        }

        private fun uuid(last: Int) = UUID.fromString("00000000-0000-4000-8000-%012x".format(last))

        // The order the contract fixes, written without the database: named people by display name, compared by code point,
        // then the unnamed; ties and the unnamed by the lowercase text of the id.
        private fun expectedOrder(rows: List<Row>): List<Row> =
            rows.sortedWith(
                compareBy<Row> { it.name == null }
                    .thenComparator { a, b -> compareCodePoints(a.name.orEmpty(), b.name.orEmpty()) }
                    .thenBy { it.id },
            )

        private fun compareCodePoints(
            a: String,
            b: String,
        ): Int {
            val x = a.codePoints().toArray()
            val y = b.codePoints().toArray()
            for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return x[i].compareTo(y[i])
            return x.size.compareTo(y.size)
        }

        @Test
        fun `case 1 - any active user, with no role, gets the active people as id and display name and nothing else`() {
            val ann = person("Ann")
            val user = fixtures.user()
            val answer = get(caller = user)
            assertEquals(200, answer.status)
            val items = checkNotNull(answer.body).get("items").elements()
            assertTrue(items.isNotEmpty())
            for (item in items) assertEquals(setOf("id", "displayName"), item.propertyNames().toSet())
            assertTrue(Row(ann.toString(), "Ann") in answer.rows)
            assertNull(answer.body.get("totalCount"), "totalCount only with includeTotal")
        }

        @Test
        fun `case 2 and 7 - an invited or disabled user and an agent not granted get 403, an agent granted it gets 200`() {
            for (status in listOf("invited", "disabled")) {
                val answer = get(caller = fixtures.user(status))
                assertEquals(403, answer.status, status)
                assertEquals("Eolent.Forbidden", answer.code, status)
            }
            val user = fixtures.user()
            val agent = fixtures.agent(user)
            assertEquals(403, get(caller = agent).status, "the Everyone role is not offered to an agent")
            fixtures.roleWith(agent.id, "Identity.People.Read")
            assertEquals(200, get(caller = agent).status)
        }

        @Test
        fun `case 2 - the group Identity-Users does not contain the permission`() {
            val manifests = ModuleDiscovery.discover().manifests
            val catalog = PermissionCatalog(manifests.flatMap { it.permissionDefinitions() })
            val people = PermissionName("Identity.People.Read")
            val users = catalog.expandGroup(PermissionName("Identity.Users"), PermissionScope.TENANT)
            assertTrue(PermissionName("Identity.Users.Read") in users)
            assertFalse(people in users)
            assertNull(catalog.definitionOf(people).parent, "declared with no parent")
            assertTrue(catalog.definitionOf(people).heldByEveryone)
            assertTrue(people in catalog.everyonePermissions)
        }

        @Test
        fun `case 3 - q matches the display name without regard to case, and never an e-mail address`() {
            val ana = person("Ana Lovelace", email = "secret.ada@alpha.example")
            person("Bob Builder", email = "ana.bob@alpha.example")
            person("Ünal Öz")
            assertEquals(listOf(ana.toString()), get(search = "ANA LOVE").rows.map { it.id })
            assertEquals(listOf(ana.toString()), get(search = "lace").rows.map { it.id })
            assertEquals(listOf("Ünal Öz"), get(search = "ÜNAL").rows.map { it.name })
            assertEquals(emptyList(), get(search = "secret.ada").rows, "an e-mail address is not matched")
            assertEquals(emptyList(), get(search = "ana.bob@alpha.example").rows, "an address typed as q finds nobody")
            assertEquals(emptyList(), get(search = "alpha.example").rows)
        }

        @Test
        fun `case 3 - the wildcards of q are taken literally`() {
            person("100% Sure")
            person("a_b")
            person("axb")
            person("Bang!")
            assertEquals(listOf("100% Sure"), get(search = "0%").rows.map { it.name })
            assertEquals(listOf("a_b"), get(search = "a_b").rows.map { it.name })
            assertEquals(listOf("Bang!"), get(search = "g!").rows.map { it.name })
            assertEquals(emptyList(), get(search = "%").rows.filter { it.name?.contains('%') != true })
        }

        @Test
        fun `case 4 - an invited or a disabled user is not returned`() {
            person("Ivo Invited", status = "invited")
            person("Dora Disabled", status = "disabled")
            val active = person("Ada Active")
            val names = get().rows.mapNotNull { it.name }
            assertEquals(listOf("Ada Active"), names)
            assertEquals(listOf(active.toString()), get(search = "a").rows.map { it.id })
            assertEquals(emptyList(), get(search = "Ivo").rows)
            assertEquals(emptyList(), get(search = "Dora").rows)
            assertEquals(2, checkNotNull(get("includeTotal=true").body).get("totalCount").intValue(), "Ada and the unnamed administrator")
        }

        @Test
        fun `case 5 - another tenant's users are never returned`() {
            person("Elsewhere Eve", tenant = OTHER_TENANT)
            val mine = person("Local Lena")
            assertEquals(listOf("Local Lena"), get().rows.mapNotNull { it.name })
            assertEquals(emptyList(), get(search = "Eve").rows)
            assertEquals(listOf(mine.toString()), get(search = "lena").rows.map { it.id })
        }

        @Test
        fun `case 6 - a limit above 200 is a validation error and so is 0`() {
            for (limit in listOf("201", "0", "-1", "abc")) {
                val answer = get("limit=$limit")
                assertEquals(400, answer.status, limit)
                assertEquals("Eolent.Validation", answer.code, limit)
            }
            assertEquals(200, get("limit=200").status)
            assertEquals(200, get("limit=1").status)
        }

        @Test
        fun `case 6 - descending is not offered and no filter is declared`() {
            assertEquals(200, get("sort=displayName").status)
            assertEquals(400, get("sort=-displayName").status)
            assertEquals(400, get("sort=createdAt").status)
            assertEquals(400, get("filter%5Bstatus%5D=active").status)
        }

        @Test
        fun `case 6 - the order is the code point order of the masked display name, then the id, with unnamed people last`() {
            val names =
                listOf(
                    "bob",
                    "Bob",
                    "alice",
                    "Älice",
                    "Zed",
                    "zed",
                    "émile",
                    "a b",
                    "A",
                    "Ａccent",
                    "😀 smile",
                    "ﬁx",
                    "Sam",
                    "Sam",
                    "Sam",
                    "10",
                    "9",
                    "_under",
                    "~tilde",
                    "ź",
                )
            val ids = mutableListOf<UUID>()
            names.forEachIndexed { i, name -> ids += person(name, id = uuid(0x10 - i % 3 + (i * 7))) }
            // The id order is by the lowercase hex text: digits before letters.
            person(null, id = UUID.fromString("a0000000-0000-4000-8000-000000000001"))
            person(null, id = UUID.fromString("90000000-0000-4000-8000-000000000001"))
            person("ann@alpha.example", id = UUID.fromString("b0000000-0000-4000-8000-000000000001"))
            person("Name with @ in it", id = UUID.fromString("00000000-0000-4000-8000-0000000000aa"))
            val answer = get("limit=200")
            assertEquals(200, answer.status)
            // The people with no name, or a name with an '@', come back as unnamed.
            val masked = answer.rows.filter { it.name == null }
            assertEquals(5, masked.size, "the administrator, two unnamed, two names with an at sign")
            assertEquals(expectedOrder(answer.rows), answer.rows)
            assertTrue(answer.rows.takeLast(masked.size).all { it.name == null }, "unnamed people last")
            assertEquals(masked.map { it.id }.sorted(), masked.map { it.id }, "by id, as lowercase text")
            // Code point, not UTF-16: U+FF21 sorts before U+1F600, and upper case before lower case.
            val named = answer.rows.mapNotNull { it.name }
            assertTrue(named.indexOf("Zed") < named.indexOf("alice"))
            assertTrue(named.indexOf("Ａccent") < named.indexOf("😀 smile"))
            assertTrue(named.indexOf("Älice") < named.indexOf("émile"))
            assertEquals(
                names.sortedWith { a, b -> compareCodePoints(a, b) },
                named.filter { it in names },
            )
        }

        @Test
        fun `case 6 - a page carries nextCursor and paging neither skips nor repeats a row, with a query too`() {
            val pats = 23
            for (i in 0 until pats) person("Pat ${i % 5}", id = uuid(0x100 + i))
            // The people with no name: one with none, one whose name has an '@', and the seeded administrator.
            person(null, id = uuid(0x200))
            person("at@home", id = uuid(0x201))
            val unnamed = 3
            for (query in listOf("", "pat", "PAT 3")) {
                val seen = mutableListOf<Row>()
                var cursor: String? = null
                var total: Int? = null
                var pages = 0
                do {
                    val part = listOfNotNull("limit=4", "includeTotal=true", cursor?.let { "cursor=$it" })
                    val answer = get(part.joinToString("&"), search = query.takeIf { it.isNotEmpty() })
                    assertEquals(200, answer.status, query)
                    assertTrue(answer.rows.size <= 4)
                    seen += answer.rows
                    total = checkNotNull(answer.body).get("totalCount").intValue()
                    cursor =
                        answer.body
                            .get("nextCursor")
                            .takeIf { !it.isNull }
                            ?.stringValue()
                    pages++
                } while (cursor != null && pages < 50)
                assertNull(cursor)
                assertEquals(total, seen.size, "totalCount counts what the pages return: $query")
                assertEquals(seen.distinct().size, seen.size, "no row twice: $query")
                assertEquals(expectedOrder(seen), seen)
                val matching =
                    if (query.isEmpty()) {
                        25 + 1
                    } else if (query == "pat") {
                        23
                    } else {
                        4
                    }
                // The administrator is the 26th person with no name, returned only for an empty q.
                assertEquals(matching, seen.size, query)
            }
            val single = get("limit=200").rows
            assertNull(get("limit=200").body!!.get("nextCursor").takeIf { !it.isNull })
            assertEquals(pats + unnamed, single.size)
        }

        @Test
        fun `case 6 - a cursor of another query or order is refused`() {
            repeat(3) { person("Cur $it") }
            val cursor = checkNotNull(get("limit=1").body).get("nextCursor").stringValue()
            assertEquals(400, get("limit=1&cursor=$cursor", search = "cur").status)
            assertEquals(400, get("cursor=garbage").status)
            assertEquals(200, get("limit=1&cursor=$cursor").status)
        }

        @Test
        fun `case 6 - the position of an unnamed person pages on`() {
            val ids = (1..3).map { person(null, id = uuid(it)) }
            val first = get("limit=2")
            val second = get("limit=2&cursor=${first.body!!.get("nextCursor").stringValue()}")
            assertEquals(200, second.status)
            assertEquals(4, first.rows.size + second.rows.size, "three unnamed and the administrator")
            assertTrue(ids.all { id -> (first.rows + second.rows).any { it.id == id.toString() } })
        }

        @Test
        fun `case 8 - a display name that is an address is not found, and is returned as an unnamed user`() {
            val address = person("sam@alpha.example", email = "sam@alpha.example")
            val unnamed = person(null)
            person("Samantha")
            // Not found by the text it holds, by a part of it, or by the address typed in.
            for (text in listOf("sam@alpha.example", "sam@", "@alpha", "alpha.example", "SAM@ALPHA.EXAMPLE")) {
                assertEquals(emptyList(), get(search = text).rows, text)
            }
            assertEquals(listOf("Samantha"), get(search = "sam").rows.map { it.name })
            // With an empty q it is one of the people with no name, and its text is not shown.
            val all = get().rows
            val shown = all.single { it.id == address.toString() }
            assertNull(shown.name)
            assertTrue(all.any { it.id == unnamed.toString() })
            assertFalse(checkNotNull(get().body).toString().contains("alpha.example"))
        }

        @Test
        fun `a user is listed with the name it has now`() {
            val id = person("Before")
            assertEquals(listOf("Before"), get(search = "before").rows.map { it.name })
            jdbc.update("update eolent_identity_principal set display_name = ? where id = ?", "After", vendor.uuid(id))
            assertEquals(emptyList(), get(search = "before").rows)
            assertEquals(listOf(id.toString()), get(search = "after").rows.map { it.id })
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
