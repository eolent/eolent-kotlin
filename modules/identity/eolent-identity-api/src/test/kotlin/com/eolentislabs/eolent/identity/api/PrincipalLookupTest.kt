package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.identity.contracts.PrincipalLookup
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val OTHER_TENANT = UUID.fromString("5d3c2b1a-9f8e-4d7c-8b6a-0e1f2a3b4c5d")

/** The principal lookup other modules use (identity-contracts), on a real database: whichever `-Peolent.db` names. */
@SpringBootTest(classes = [EveryoneTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PrincipalLookupTest
    @Autowired
    constructor(
        private val lookup: PrincipalLookup,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
    ) {
        private val vendor by lazy { SqlVendor.of(dataSource) }
        private val fixtures by lazy { EveryoneFixtures(jdbc, dataSource) }

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            fixtures.clear()
            jdbc.update("delete from eolent_identity_principal where tenant_id = ?", vendor.uuid(OTHER_TENANT))
        }

        private fun person(
            name: String?,
            status: String = "active",
            kind: String = "user",
            tenant: UUID = TENANT,
        ): UUID {
            val id = UUID.randomUUID()
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, display_name, status, source, issuer, subject, " +
                    "created_at, updated_at, version) values (?, ?, ?, ?, ?, ?, 'seed', null, null, ?, ?, 'v1')",
                vendor.uuid(id),
                vendor.uuid(tenant),
                kind,
                "$id@lookup.example",
                name,
                status,
                now,
                now,
            )
            return id
        }

        private fun <T> inTenant(
            tenant: UUID = TENANT,
            block: () -> T,
        ): T = TenantContext.inTenant(tenant, block)

        @Test
        fun `get answers a principal of the tenant whatever its status and never another tenant's`() {
            val active = person("Ada")
            val disabled = person("Old Colleague", status = "disabled")
            val theirs = person("Mallory", tenant = OTHER_TENANT)
            assertEquals("Ada", inTenant { lookup.get(active) }?.displayName)
            assertEquals("Old Colleague", inTenant { lookup.get(disabled) }?.displayName)
            assertNull(inTenant { lookup.get(theirs) })
            val address = person("ada@corp.example")
            assertNull(inTenant { lookup.get(address) }?.displayName)
            assertNotNull(inTenant { lookup.get(address) })
            assertEquals(
                listOf(null, "Ada"),
                inTenant { lookup.getMany(listOf(address, active)) }.sortedBy { it.displayName }.map { it.displayName },
            )
            assertNull(inTenant { lookup.get(UUID.randomUUID()) })
            assertNotNull(inTenant(OTHER_TENANT) { lookup.get(theirs) })
        }

        @Test
        fun `getMany leaves out unknown ids, answers by id and looks up more than one query holds in parts`() {
            val first = person("First")
            val last = person(null)
            val theirs = person("Theirs", tenant = OTHER_TENANT)
            val unknown = List(PrincipalDirectory.MAX_ITEMS * 2) { UUID.randomUUID() }
            val found = inTenant { lookup.getMany(listOf(first) + unknown + listOf(last, theirs, first)) }
            assertEquals(listOf(first, last).sortedBy { it.toString() }, found.map { it.id })
            assertTrue(inTenant { lookup.getMany(emptyList()) }.isEmpty())
        }

        @Test
        fun `search lists the active users by masked name, code point order, unnamed last, and pages by cursor`() {
            person("Zoe")
            person("adam")
            person("Adam")
            person("a@b.example")
            person(null)
            person("Hidden", status = "disabled")
            person("Robot", kind = "agent")
            person("Other", tenant = OTHER_TENANT)
            val all = inTenant { lookup.search(null, null, PrincipalDirectory.MAX_ITEMS) }
            // The tenant's seeded administrator is an active user with no name: the third unnamed person.
            assertEquals(listOf("Adam", "Zoe", "adam", null, null, null), all.items.map { it.displayName })
            assertEquals(6, all.totalCount)
            assertNull(all.nextCursor)
            val seen = mutableListOf<UUID>()
            var cursor: String? = null
            do {
                val page = inTenant { lookup.search(null, cursor, 2) }
                seen += page.items.map { it.id }
                cursor = page.nextCursor
            } while (cursor != null)
            assertEquals(all.items.map { it.id }, seen)
        }

        @Test
        fun `a page that ends on a user with an empty display name issues a cursor the next request accepts`() {
            val empty = person("")
            person("Zoe")
            person("Adam")
            val seen = mutableListOf<UUID>()
            var cursor: String? = null
            do {
                val page = inTenant { lookup.search(null, cursor, 1) }
                seen += page.items.map { it.id }
                cursor = page.nextCursor
            } while (cursor != null)
            assertEquals(empty, seen.first())
            assertEquals(inTenant { lookup.search(null, null, PrincipalDirectory.MAX_ITEMS) }.items.map { it.id }, seen)
        }

        @Test
        fun `search matches the name only, ignoring case, taking wildcards literally, and an unnamed user only without a query`() {
            person("Ada Lovelace")
            person("Grace Hopper")
            person("100% Real")
            person("a@ada.example")
            person(null)
            assertEquals(listOf("Ada Lovelace"), inTenant { lookup.search("LOVE", null, 10) }.items.map { it.displayName })
            assertEquals(listOf("100% Real"), inTenant { lookup.search("100%", null, 10) }.items.map { it.displayName })
            assertTrue(inTenant { lookup.search("%", null, 10) }.items.size == 1)
            assertTrue(inTenant { lookup.search("ada.example", null, 10) }.items.isEmpty())
            assertEquals(1, inTenant { lookup.search("hop", null, 10) }.totalCount)
            // Five people made here and the seeded administrator, who has no name.
            assertEquals(6, inTenant { lookup.search("", null, 10) }.items.size)
        }

        @Test
        fun `a limit outside 1 to 200 and a cursor this lookup did not issue are refused`() {
            assertFailsWith<IllegalArgumentException> { inTenant { lookup.search(null, null, 0) } }
            assertFailsWith<IllegalArgumentException> { inTenant { lookup.search(null, null, PrincipalDirectory.MAX_ITEMS + 1) } }
            assertFailsWith<ValidationException> { inTenant { lookup.search(null, "not a cursor", 10) } }
            assertFailsWith<ValidationException> { inTenant { lookup.search(null, "AAAA", 10) } }
            // A cursor made by hand, an empty name, and a cursor of another query are not the lookup's.
            val forged = { text: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray()) }
            val id = UUID.randomUUID()
            assertFailsWith<ValidationException> { inTenant { lookup.search(null, forged("N\u0000$id"), 10) } }
            assertFailsWith<ValidationException> { inTenant { lookup.search(null, forged("x\u0000Nada\u0000$id"), 10) } }
            person("Ann")
            person("Anna")
            val page = inTenant { lookup.search("an", null, 1) }
            val cursor = assertNotNull(page.nextCursor)
            assertNotNull(inTenant { lookup.search("an", cursor, 1) })
            assertFailsWith<ValidationException> { inTenant { lookup.search("zz", cursor, 1) } }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
