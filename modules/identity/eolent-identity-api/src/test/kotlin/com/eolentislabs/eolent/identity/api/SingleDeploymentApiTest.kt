package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.web.DiscoveredModules
import com.eolentislabs.eolent.web.ModuleDiscovery
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val BUILT_IN = UUID.fromString("7c2a1f0e-4c1f-4d9a-9a70-2b3e8f1d6c11")
private const val FIRST = "first@single.example"
private const val FIRST_SUBJECT = "first-admin"
private const val NO_TENANTS_MODULE = "spring.autoconfigure.exclude=com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration"

/** An application with the identity module and without the tenants module (hub ADR 0023). */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class WithoutTenantsApplication {
    @Bean
    open fun modules(): DiscoveredModules {
        val found = ModuleDiscovery.discover()
        return DiscoveredModules(found.manifests.filter { it.name != "tenants" }, found.messages)
    }
}

/** A `single` deployment with the identity module (hub ADR 0017, plan step K-S2), on a database of its own tenant. */
@SpringBootTest(
    classes = [WithoutTenantsApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        NO_TENANTS_MODULE,
        "eolent.tenancy.mode=single",
        "eolent.tenancy.built-in-tenant-id=7c2a1f0e-4c1f-4d9a-9a70-2b3e8f1d6c11",
        "eolent.tenancy.built-in-tenant-name=Acme",
        "eolent.identity.bootstrap.tenant-administrators[0]=$FIRST",
        "eolent.identity.bootstrap.tenant-administrators[1]=",
        "eolent.identity.host-seed=",
        // What application.properties of the other tests configures for a multi deployment, emptied here.
        "eolent.identity.seed[0].tenant-id=",
        "eolent.identity.seed[0].principal-id=0192f000-0000-7000-8000-0000000005ad",
        "eolent.identity.seed[0].email=seeded@single.example",
        "eolent.identity.seed[0].administrator=true",
    ],
)
@AutoConfigureRestTestClient
class SingleDeploymentApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val jdbc: JdbcTemplate,
        @param:Qualifier("eolentIdentitySeed") private val startup: ApplicationRunner,
    ) {
        private val mapper = JsonMapper.builder().build()

        private fun get(
            path: String,
            token: String,
        ): Pair<Int, tools.jackson.databind.JsonNode> {
            val result =
                client
                    .get()
                    .uri(path)
                    .headers { it.setBearerAuth(token) }
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to mapper.readTree(result.responseBody ?: "{}")
        }

        @Test
        fun `the first administrator signs in with a token that names no tenant`() {
            val token = providerToken(FIRST_SUBJECT, FIRST, verified = true, tenant = null)
            val (status, body) = get("/api/v1/me/access", token)
            assertEquals(200, status, body.toString())
            assertEquals("single", body.get("tenancy").stringValue())
            assertEquals(BUILT_IN.toString(), body.get("tenantId").stringValue())
            assertEquals("Acme", body.get("tenantName").stringValue())
            val permissions = body.get("permissions")
            assertTrue((0 until permissions.size()).any { permissions.get(it).stringValue() == "Identity.Users.Invite" })
            assertEquals(200, get("/api/v1/users", token).first)
        }

        @Test
        fun `a later start does not give back what was taken from a first administrator`() {
            val disabled = "update eolent_identity_principal set status = ? where email = ?"
            val status = "select status from eolent_identity_principal where email = ?"
            val before = jdbc.queryForObject(status, String::class.java, FIRST)!!
            jdbc.update(disabled, "disabled", FIRST)
            try {
                startup.run(DefaultApplicationArguments())
                assertEquals("disabled", jdbc.queryForObject(status, String::class.java, FIRST))
            } finally {
                jdbc.update(disabled, before, FIRST)
            }
        }

        @Test
        fun `a token of another tenant, and a person nobody invited, are refused`() {
            val other = providerToken("x-${UUID.randomUUID()}", FIRST, verified = true, tenant = UUID.randomUUID().toString())
            assertEquals(401, get("/api/v1/me/access", other).first)
            val unknown = providerToken("y-${UUID.randomUUID()}", "unknown@single.example", verified = true, tenant = null)
            assertEquals(401, get("/api/v1/me/access", unknown).first)
        }

        @Test
        fun `host operations are not offered, and no host operator exists`() {
            val token = providerToken(FIRST_SUBJECT, FIRST, verified = true, tenant = null)
            assertEquals(404, get("/api/v1/host/operators", token).first)
            assertEquals(0, jdbc.queryForObject("select count(*) from eolent_identity_host_operator", Int::class.java))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = SingleDatabase.register(registry)
        }
    }

/** The same application in a `multi` deployment: identity starts and serves without the tenants module. */
@SpringBootTest(
    classes = [WithoutTenantsApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [NO_TENANTS_MODULE],
)
@AutoConfigureRestTestClient
class WithoutTenantsMultiApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
    ) {
        @Test
        fun `a tenant nobody knows of has no users`() {
            // The seed's administrator of alpha, who would sign in if alpha were a tenant here.
            val token = providerToken("z-${UUID.randomUUID()}", "Admin@Alpha.example", verified = true)
            val status =
                client
                    .get()
                    .uri("/api/v1/me/access")
                    .headers { it.setBearerAuth(token) }
                    .exchange()
                    .returnResult(String::class.java)
                    .status
                    .value()
            assertEquals(401, status)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = SingleDatabase.register(registry)
        }
    }

/** The settings a deployment mode refuses. */
class TenancySettingsTest {
    private val single = TenancyOptions(mode = TenancyMode.SINGLE, builtInTenantId = BUILT_IN)

    private fun problems(
        properties: IdentityProperties,
        tenancy: TenancyOptions,
    ) = IdentityUsersConfiguration.tenancyProblems(properties, tenancy, production = false).joinToString(" ")

    @Test
    fun `single refuses host operators, a seed of another tenant and a broken address`() {
        val properties =
            IdentityProperties(
                bootstrap =
                    IdentityProperties.Bootstrap(
                        hostOperators = listOf(IdentityProperties.BootstrapOperator("https://idp.example", "op")),
                        tenantAdministrators = listOf("not an address"),
                    ),
                hostSeed = listOf(IdentityProperties.HostSeed(UUID.randomUUID(), administrator = true)),
                seed = listOf(IdentityProperties.Seed(UUID.randomUUID(), UUID.randomUUID(), "a@b.example")),
            )
        val problems = problems(properties, single)
        for (key in listOf("host-operators", "host-seed", "eolent.identity.seed", "tenant-administrators")) {
            assertTrue(key in problems, problems)
        }
    }

    @Test
    fun `multi refuses tenant administrators and a seed without a tenant`() {
        val properties =
            IdentityProperties(
                bootstrap = IdentityProperties.Bootstrap(tenantAdministrators = listOf("a@b.example")),
                seed = listOf(IdentityProperties.Seed(principalId = UUID.randomUUID(), email = "a@b.example")),
            )
        val problems = problems(properties, TenancyOptions())
        assertTrue("tenant-administrators" in problems && "tenant-id" in problems, problems)
        assertEquals("", problems(IdentityProperties(), TenancyOptions()))
    }
}
