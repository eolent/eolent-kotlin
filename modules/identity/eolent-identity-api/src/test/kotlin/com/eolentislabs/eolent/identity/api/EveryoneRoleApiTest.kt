package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.manifest.ManifestPermission
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.DiscoveredModules
import com.eolentislabs.eolent.web.ModuleDiscovery
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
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
import kotlin.test.assertTrue

/** The permission the Everyone role will hold in production (hub spec/permissions.md section 2); no module declares it yet. */
internal val PEOPLE_READ = PermissionName("Identity.People.Read")

/**
 * A host in which the identity module declares `Identity.People.Read` with `heldByEveryone`, as the people picker will:
 * nothing in production does yet, and the list of the kernel (`EveryonePermissions.LIST`) is not changed for the test.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class EveryoneTestApplication {
    @Bean
    open fun everyoneTestModules(): DiscoveredModules = modulesWithPeopleRead()
}

internal fun JsonNode.texts(): List<String> = (0 until size()).map { get(it).stringValue() }

/** The modules on the classpath, with the identity module declaring [PEOPLE_READ] as held by everyone. */
internal fun modulesWithPeopleRead(): DiscoveredModules {
    val found = ModuleDiscovery.discover()
    val declared = ManifestPermission(PEOPLE_READ.value, displayName = "See the people", heldByEveryone = true)
    return DiscoveredModules(
        found.manifests.map { if (it.name == "identity") it.copy(permissions = it.permissions + declared) else it },
        found.messages,
    )
}

/** Users of one tenant in each status, and agents, inserted as the rows sign-in and invitation would leave. */
internal class EveryoneFixtures(
    private val jdbc: JdbcTemplate,
    private val dataSource: DataSource,
) {
    private val vendor = SqlVendor.of(dataSource)

    fun principal(
        kind: String,
        status: String,
    ): UUID {
        val id = UUID.randomUUID()
        val now = vendor.instant(Instant.now())
        jdbc.update(
            "insert into eolent_identity_principal (id, tenant_id, kind, email, status, source, issuer, subject, " +
                "created_at, updated_at, version) values (?, ?, ?, ?, ?, 'seed', null, null, ?, ?, 'v1')",
            vendor.uuid(id),
            vendor.uuid(TENANT),
            kind,
            "p-$id@alpha.example",
            status,
            now,
            now,
        )
        return id
    }

    fun user(status: String = "active") = Caller(PrincipalKind.USER, principal("user", status), TENANT)

    /** An agent with its own principal row, acting for [user]. */
    fun agent(user: Caller) = Caller(PrincipalKind.AGENT, principal("agent", "active"), TENANT, user.id)

    /** A role with [permission] granted, given to [principalId] (a user or an agent). */
    fun roleWith(
        principalId: UUID,
        permission: String,
    ) {
        val role = UUID.randomUUID()
        val now = vendor.instant(Instant.now())
        jdbc.update(
            "insert into eolent_identity_role (id, tenant_id, name, normalized_name, description, is_administrator, created_at, " +
                "updated_at, version) values (?, ?, ?, ?, null, ?, ?, ?, 'v1')",
            vendor.uuid(role),
            vendor.uuid(TENANT),
            "r-$role",
            "r-$role",
            false,
            now,
            now,
        )
        jdbc.update(
            "insert into eolent_identity_role_grant (role_id, tenant_id, permission, created_at) values (?, ?, ?, ?)",
            vendor.uuid(role),
            vendor.uuid(TENANT),
            permission,
            now,
        )
        jdbc.update(
            "insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at) values (?, ?, ?, ?)",
            vendor.uuid(principalId),
            vendor.uuid(role),
            vendor.uuid(TENANT),
            now,
        )
    }

    fun clear() {
        jdbc.update("delete from eolent_identity_role_assignment where principal_id <> ?", vendor.uuid(ADMIN.id))
        jdbc.update("delete from eolent_identity_role_grant")
        jdbc.update("delete from eolent_identity_role where is_administrator = ?", false)
        jdbc.update("delete from eolent_identity_principal where id <> ?", vendor.uuid(ADMIN.id))
    }
}

/** The built-in Everyone role on a real database (hub ADR 0038): the conformance cases 1, 2, 4, 5 and 7 of the plan. */
@SpringBootTest(classes = [EveryoneTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class EveryoneRoleApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val access: AccessEvaluator,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val fixtures = EveryoneFixtures(jdbc, dataSource)

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            fixtures.clear()
        }

        private fun permissionsOnTheAccessEndpoint(caller: Caller): List<String> {
            val body =
                client
                    .get()
                    .uri("/api/v1/me/access")
                    .headers { it.setBearerAuth(tokens.issue(caller)) }
                    .exchange()
                    .returnResult(String::class.java)
                    .responseBody
            return mapper.readTree(body).get("permissions").texts()
        }

        @Test
        fun `case 1 - an active user with no role holds the permission and the access endpoint lists it`() {
            val user = fixtures.user()
            assertTrue(access.holds(user, TENANT, PEOPLE_READ))
            assertEquals(listOf("Identity.People.Read"), permissionsOnTheAccessEndpoint(user))
        }

        @Test
        fun `case 2 - an invited and a disabled user hold nothing of it`() {
            for (status in listOf("invited", "disabled")) {
                val user = fixtures.user(status)
                assertFalse(access.holds(user, TENANT, PEOPLE_READ), status)
                assertEquals(emptySet(), access.effectivePermissions(user, TENANT), status)
            }
        }

        @Test
        fun `case 4 - a permission without the property is held only through a role`() {
            val user = fixtures.user()
            val users = PermissionName("Identity.Users.Read")
            assertFalse(access.holds(user, TENANT, users))
            fixtures.roleWith(user.id, users.value)
            assertTrue(access.holds(user, TENANT, users))
            assertEquals(setOf(PEOPLE_READ, users), access.effectivePermissions(user, TENANT))
        }

        @Test
        fun `case 5 - an agent holds an Everyone permission only when it was explicitly granted it`() {
            val user = fixtures.user()
            val agent = fixtures.agent(user)
            assertFalse(access.holds(agent, TENANT, PEOPLE_READ), "not granted to the agent itself: the role is not offered to agents")
            assertEquals(emptySet(), access.effectivePermissions(agent, TENANT))
            fixtures.roleWith(agent.id, PEOPLE_READ.value)
            assertTrue(access.holds(agent, TENANT, PEOPLE_READ))
            // Never more than the user it acts for: a disabled user's agent holds nothing, whatever it was granted.
            val gone = fixtures.user("disabled")
            val agentOfGone = fixtures.agent(gone)
            fixtures.roleWith(agentOfGone.id, PEOPLE_READ.value)
            assertFalse(access.holds(agentOfGone, TENANT, PEOPLE_READ))
        }

        @Test
        fun `case 7 - a user created later holds it with no write, and nothing is stored for the role`() {
            fun stored() =
                jdbc.queryForObject(
                    "select count(*) from eolent_identity_role_grant where permission = ?",
                    Int::class.java,
                    PEOPLE_READ.value,
                )
            val assignments = { jdbc.queryForObject("select count(*) from eolent_identity_role_assignment", Int::class.java) }
            val before = assignments()
            val late = fixtures.user()
            assertTrue(access.holds(late, TENANT, PEOPLE_READ))
            assertEquals(0, stored())
            assertEquals(before, assignments())
        }

        @Test
        fun `the tenant administrator lists it among every tenant permission`() {
            assertTrue("Identity.People.Read" in permissionsOnTheAccessEndpoint(ADMIN))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
