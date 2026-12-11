package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val BUILT_IN_TENANT = "5d1c7a42-8e0b-4f3e-b6a1-3c9e2f7d4b18"
private const val ADMINISTRATOR = "owner@switch.example"
private const val ADMINISTRATOR_SUBJECT = "switch-owner"
private const val COLLEAGUE = "ann@switch.example"
private const val ROLE_NAME = "Accountants"

/** The database the two runs of [SingleToMultiTest] share; no other test touches it. */
private object SwitchDatabase : DatabaseOfItsOwn()

/**
 * The move of one database from a `single` host to a `multi` host (hub ADR 0017, plan step K-S5, the procedure in a
 * generated application's `DEPLOYMENT.md`): the same database is used by two runs of the host, one after the other.
 *
 * It covers what the identity module keeps for a tenant: a role by the same id, the users and their roles unchanged,
 * the first administrator invited once, the tenants module's tables and the built-in tenant created in it with the
 * same id, its creation event delivered without an error, and the sign-in of a token that names the tenant against one
 * that does not. It does not cover another module's own entities (they carry the same `tenant_id`, which is why no
 * migration is needed), a real identity provider's claim mapping, or the host operators.
 */
class SingleToMultiTest {
    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newHttpClient()

    private class Run(
        val context: ConfigurableApplicationContext,
        val port: Int,
    )

    private fun start(
        application: Class<*>,
        vararg settings: String,
    ): Run {
        val database = mutableMapOf<String, String>()
        SwitchDatabase.register(DynamicPropertyRegistry { name, value -> database[name] = value.get().toString() })
        val arguments =
            (
                database.map { (name, value) -> "--$name=$value" } +
                    listOf("--server.port=0", "--eolent.identity.seed=", "--eolent.identity.host-seed=") +
                    settings
            ).toTypedArray()
        val context = SpringApplication(application).run(*arguments)
        return Run(context, checkNotNull(context.environment.getProperty("local.server.port")).toInt())
    }

    private fun get(
        run: Run,
        path: String,
        token: String,
    ): Pair<Int, JsonNode> = send(run, HttpRequest.newBuilder(URI("http://localhost:${run.port}$path")).GET(), token)

    private fun post(
        run: Run,
        path: String,
        body: Map<String, Any>,
        token: String,
    ): Pair<Int, JsonNode> =
        send(
            run,
            HttpRequest
                .newBuilder(URI("http://localhost:${run.port}$path"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))),
            token,
        )

    private fun send(
        run: Run,
        request: HttpRequest.Builder,
        token: String,
    ): Pair<Int, JsonNode> {
        check(run.context.isActive)
        val answer = http.send(request.header("Authorization", "Bearer $token").build(), HttpResponse.BodyHandlers.ofString())
        return answer.statusCode() to mapper.readTree(answer.body().ifEmpty { "{}" })
    }

    private fun items(body: JsonNode): List<JsonNode> = body.get("items").let { items -> (0 until items.size()).map { items.get(it) } }

    /** What the deployment holds that must be the same after the switch: role ids by name, user ids by address. */
    private class Snapshot(
        val roles: Map<String, String>,
        val users: Map<String, String>,
        val usersRoles: Map<String, Set<String>>,
    )

    private fun snapshot(
        run: Run,
        token: String,
    ): Snapshot {
        val roles = items(get(run, "/api/v1/roles", token).second)
        val users = items(get(run, "/api/v1/users", token).second)
        return Snapshot(
            roles.associate { it.get("name").stringValue() to it.get("id").stringValue() },
            users.associate { it.get("email").stringValue() to it.get("id").stringValue() },
            users.associate { user ->
                user.get("email").stringValue() to
                    (user.get("roleIds")?.let { ids -> (0 until ids.size()).map { ids.get(it).stringValue() }.toSet() } ?: emptySet())
            },
        )
    }

    /** The host as a new application starts: single, no tenants module, the first administrator by invitation. */
    private fun runSingle(): Snapshot {
        val before: Snapshot
        val single =
            start(
                WithoutTenantsApplication::class.java,
                "--spring.autoconfigure.exclude=com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration",
                "--eolent.tenancy.mode=single",
                "--eolent.tenancy.built-in-tenant-id=$BUILT_IN_TENANT",
                "--eolent.tenancy.built-in-tenant-name=Acme",
                "--eolent.identity.bootstrap.tenant-administrators[0]=$ADMINISTRATOR",
            )
        try {
            val token = providerToken(ADMINISTRATOR_SUBJECT, ADMINISTRATOR, verified = true, tenant = null)
            val access = get(single, "/api/v1/me/access", token)
            assertEquals(200, access.first, access.second.toString())
            assertEquals("single", access.second.get("tenancy").stringValue())
            // Step 1 of the procedure: a single host accepts the tenant claim of the built-in tenant ahead of the switch.
            val claimed = providerToken(ADMINISTRATOR_SUBJECT, ADMINISTRATOR, verified = true, tenant = BUILT_IN_TENANT)
            assertEquals(200, get(single, "/api/v1/me/access", claimed).first)
            val role = post(single, "/api/v1/roles", mapOf("name" to ROLE_NAME), token)
            assertEquals(201, role.first, role.second.toString())
            val invited =
                post(single, "/api/v1/users", mapOf("email" to COLLEAGUE, "roleIds" to listOf(role.second.get("id").stringValue())), token)
            assertEquals(201, invited.first, invited.second.toString())
            before = snapshot(single, token)
        } finally {
            single.context.close()
        }
        return before
    }

    /** The one change of configuration and the restart: multi, the tenants module, the built-in tenant seeded. */
    private fun runMulti(before: Snapshot) {
        val multi =
            start(
                IdentityTestApplication::class.java,
                "--eolent.tenants.seed[0].id=$BUILT_IN_TENANT",
                "--eolent.tenants.seed[0].slug=acme",
                "--eolent.tenants.seed[0].name=Acme",
            )
        try {
            val jdbc = JdbcTemplate(multi.context.getBean(DataSource::class.java))
            // The tenant's creation event is delivered; the identity module only ensures what exists and invites nobody.
            multi.context.getBean(OutboxDispatcher::class.java).dispatchDue()
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from eolent_outbox where type = ? and delivered_at is not null",
                    Int::class.java,
                    "tenants.tenant.created",
                ),
            )
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from eolent_outbox where dead = ? or last_error is not null", Int::class.java, true),
            )
            val tenant = multi.context.getBean(TenantLookup::class.java).get(UUID.fromString(BUILT_IN_TENANT))
            assertEquals("Acme", tenant?.name, "the built-in tenant exists in the tenants module with its id")

            // The people of the tenant sign in with the tenant claim; their data is what single left.
            val token = providerToken(ADMINISTRATOR_SUBJECT, ADMINISTRATOR, verified = true, tenant = BUILT_IN_TENANT)
            val access = get(multi, "/api/v1/me/access", token)
            assertEquals(200, access.first, access.second.toString())
            assertEquals("multi", access.second.get("tenancy").stringValue())
            assertEquals(BUILT_IN_TENANT, access.second.get("tenantId").stringValue())
            val after = snapshot(multi, token)
            assertEquals(before.roles, after.roles, "the roles, the administrator role included, keep their ids")
            assertEquals(before.users, after.users, "the users keep their ids")
            assertEquals(before.usersRoles, after.usersRoles)
            assertNotEquals(emptySet(), after.usersRoles.getValue(ADMINISTRATOR))
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from eolent_identity_principal where lower(email) = ?",
                    Int::class.java,
                    ADMINISTRATOR,
                ),
                "the first administrator is not invited twice",
            )

            // A token without the claim means a host principal now. One that names no operator is refused at sign-in;
            // a host principal that is accepted (an own token here) cannot reach a tenant's data without naming one.
            val withoutClaim = providerToken(ADMINISTRATOR_SUBJECT, ADMINISTRATOR, verified = true, tenant = null)
            assertEquals(401, get(multi, "/api/v1/users", withoutClaim).first)
            val host = get(multi, "/api/v1/users", multi.context.getBean(OwnTokenIssuer::class.java).issue(HOST_ADMIN))
            assertEquals(400, host.first, host.second.toString())
            assertEquals("Eolent.TenantRequired", host.second.get("code").stringValue())
        } finally {
            multi.context.close()
        }
    }

    @Test
    fun `a database used by a single host is read by a multi host with the built-in tenant's id`() {
        val before = runSingle()
        assertTrue(ROLE_NAME in before.roles && ADMINISTRATOR in before.users && COLLEAGUE in before.users, before.users.toString())
        runMulti(before)
    }
}
