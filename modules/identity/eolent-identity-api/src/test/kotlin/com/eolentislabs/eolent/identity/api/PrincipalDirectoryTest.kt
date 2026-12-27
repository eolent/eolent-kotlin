package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val SECOND_TENANT = UUID.fromString("5d3c2b1a-9f8e-4d7c-8b6a-0e1f2a3b4c5d")

/** The principal directory other modules use (identity-contracts), on a real database: whichever `-Peolent.db` names. */
@SpringBootTest(classes = [EveryoneTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PrincipalDirectoryTest
    @Autowired
    constructor(
        private val directory: PrincipalDirectory,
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
            jdbc.update("delete from eolent_identity_principal where tenant_id = ?", vendor.uuid(SECOND_TENANT))
        }

        private fun person(
            email: String,
            name: String? = null,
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
                email,
                name,
                status,
                now,
                now,
            )
            return id
        }

        private fun role(
            name: String,
            vararg holders: UUID,
            tenant: UUID = TENANT,
        ) {
            val role = UUID.randomUUID()
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_role (id, tenant_id, name, normalized_name, description, is_administrator, created_at, " +
                    "updated_at, version) values (?, ?, ?, ?, null, ?, ?, ?, 'v1')",
                vendor.uuid(role),
                vendor.uuid(tenant),
                name,
                name.lowercase(),
                false,
                now,
                now,
            )
            holders.forEach {
                jdbc.update(
                    "insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at) values (?, ?, ?, ?)",
                    vendor.uuid(it),
                    vendor.uuid(role),
                    vendor.uuid(tenant),
                    now,
                )
            }
        }

        private fun <T> inTenant(
            tenant: UUID = TENANT,
            block: () -> T,
        ): T = TenantContext.inTenant(tenant, block)

        @Test
        fun `role holders are the active users of the role, by id, whatever the case of the name`() {
            val active = person("a@alpha.example")
            val other = person("b@alpha.example")
            val invited = person("c@alpha.example", status = "invited")
            val disabled = person("d@alpha.example", status = "disabled")
            val agent = person("e@alpha.example", kind = "agent")
            val outside = person("f@alpha.example")
            role("Approvers", active, other, invited, disabled, agent)
            role("Others", outside)
            val expected = listOf(active, other).sortedBy { it.toString() }
            assertEquals(expected, inTenant { directory.roleHolderIds("approvers") })
            assertEquals(expected, inTenant { directory.roleHolderIds("  APPROVERS ") })
            assertTrue(inTenant { directory.roleHolderIds("nobody") }.isEmpty())
        }

        @Test
        fun `another tenant's role and users are never answered`() {
            val mine = person("m@alpha.example")
            val theirs = person("t@beta.example", tenant = SECOND_TENANT)
            role("Approvers", mine)
            role("Approvers", theirs, tenant = SECOND_TENANT)
            assertEquals(listOf(mine), inTenant { directory.roleHolderIds("Approvers") })
            assertEquals(listOf(theirs), inTenant(SECOND_TENANT) { directory.roleHolderIds("Approvers") })
            assertTrue(inTenant { directory.contacts(listOf(theirs)) }.isEmpty())
        }

        @Test
        fun `contacts give the address and name of active users only, and never a made-up address`() {
            val named = person("Named@Alpha.Example", "Ada")
            val nameless = person("plain@alpha.example")
            val madeUp = person("0f0f@no-email.invalid", "No Address")
            val invited = person("i@alpha.example", status = "invited")
            val disabled = person("x@alpha.example", status = "disabled")
            val agent = person("g@alpha.example", kind = "agent")
            val contacts =
                inTenant { directory.contacts(listOf(named, nameless, madeUp, invited, disabled, agent, UUID.randomUUID(), named)) }
                    .associateBy { it.id }
            assertEquals(setOf(named, nameless, madeUp), contacts.keys)
            assertEquals("Ada", contacts.getValue(named).displayName)
            assertEquals("named@alpha.example", contacts.getValue(named).email?.lowercase())
            assertNull(contacts.getValue(nameless).displayName)
            assertNull(contacts.getValue(madeUp).email)
            assertEquals("No Address", contacts.getValue(madeUp).displayName)
            assertEquals("PrincipalContact", contacts.getValue(named).toString())
            assertTrue(inTenant { directory.contacts(emptyList()) }.isEmpty())
        }

        @Test
        fun `more ids than one query holds are looked up in parts and answered by id`() {
            val first = person("first@alpha.example")
            val last = person("last@alpha.example")
            val unknown = List(PrincipalDirectory.MAX_ITEMS * 2) { UUID.randomUUID() }
            val ids = listOf(first) + unknown + listOf(last)
            val found = inTenant { directory.contacts(ids) }.map { it.id }
            assertEquals(listOf(first, last).sortedBy { it.toString() }, found)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
