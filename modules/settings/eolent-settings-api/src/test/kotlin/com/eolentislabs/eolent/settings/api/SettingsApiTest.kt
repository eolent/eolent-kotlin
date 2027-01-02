package com.eolentislabs.eolent.settings.api

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.settings.SettingKey
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.SettingStore
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
private val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
private val USER_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT_A.id)
private val USER_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), TENANT_B.id)
private val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-00000000000c"), null)

private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class SettingsTestApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = listOf(TENANT_A, TENANT_B).firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = listOf(TENANT_A, TENANT_B).firstOrNull { it.slug == slug }
        }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> =
                if (principalId == USER_A.id || principalId == USER_B.id) {
                    setOf(PermissionName("Settings.Settings.Read"), PermissionName("Settings.Settings.Manage"))
                } else {
                    emptySet()
                }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> =
                if (principalId == OPERATOR.id) {
                    setOf(PermissionName("Settings.HostSettings.Read"), PermissionName("Settings.HostSettings.Manage"))
                } else {
                    emptySet()
                }

            override fun isHostAdministrator(principalId: UUID) = false
        }
}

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

/** The settings operations (hub spec/settings.md section 3) and secret settings (section 2) on a real database. */
@SpringBootTest(
    classes = [SettingsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.list.cursor-key=TcAS+ph7jMzqM7r5BiCovH76kSB6ZV+kIkinv+N6GbA=",
        "eolent.secrets.inline-keys.k1=s0rxNn6KpBzMujQfj2XwWuIctUAhibfvzDa2GqDsjYs=",
        "eolent.secrets.current-key=k1",
    ],
)
@AutoConfigureRestTestClient
class SettingsApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val store: SettingStore,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val secret = "sk_live_" + UUID.randomUUID()

        private class Answer(
            val status: Int,
            val text: String,
            val body: JsonNode?,
        )

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_setting")
            jdbc.update("delete from eolent_outbox")
        }

        private fun call(
            method: String,
            path: String,
            caller: Caller = USER_A,
            body: Any? = null,
        ): Answer {
            val spec =
                client
                    .method(HttpMethod.valueOf(method))
                    .uri(path)
                    .headers { it.setBearerAuth(tokens.issue(caller)) }
            val result = (if (body != null) spec.body(body) else spec).exchange().returnResult(String::class.java)
            val text = result.responseBody.orEmpty()
            return Answer(result.status.value(), text, text.takeIf { it.isNotEmpty() }?.let(mapper::readTree))
        }

        @Test
        fun `a secret is never returned, only whether and when it was set, and it is stored encrypted`() {
            val set = call("PUT", "/api/v1/settings/Widgets.Register.ApiKey", body = mapOf("value" to secret))
            assertEquals(200, set.status, set.text)
            assertFalse(secret in set.text)
            val read = call("GET", "/api/v1/settings/Widgets.Register.ApiKey")
            assertTrue(read.body!!.get("isSet").booleanValue())
            assertNotNull(read.body.get("updatedAt").stringValue())
            assertFalse(read.body.has("value"), read.text)
            assertEquals("secret", read.body.get("valueType").stringValue())
            val list = call("GET", "/api/v1/settings")
            assertFalse(secret in list.text)
            assertEquals(
                listOf("Widgets.Hooks.Secret", "Widgets.Register.ApiKey", "Widgets.Theme"),
                list.body!!
                    .get("items")
                    .elements()
                    .map { it.get("name").stringValue() },
            )
            val stored = jdbc.queryForList("select value_json from eolent_setting", String::class.java).single()!!
            assertFalse(secret in stored, stored)
            assertTrue(stored.contains("v1:k1:"), stored)
            // The audit entry of the change is redacted and has no value.
            val entry = jdbc.queryForObject("select json from eolent_outbox where type = 'audit.entry.recorded'", String::class.java)!!
            assertFalse(secret in entry)
            val change =
                mapper
                    .readTree(entry)
                    .get("data")
                    .get("changes")
                    .get(0)
            assertEquals("/value", change.get("path").stringValue())
            assertTrue(change.get("redacted").booleanValue())
            assertFalse(change.has("old") || change.has("new"))
            assertEquals(
                "Settings.SettingValue",
                mapper
                    .readTree(entry)
                    .get("data")
                    .get("resource")
                    .get("type")
                    .stringValue(),
            )
        }

        @Test
        fun `the description does not list value and updatedAt as required, because a setting without them leaves them out`() {
            val schema = call("GET", "/openapi/v1.json").body!!.at("/components/schemas/SettingResponse")
            val required = schema.get("required").elements().map { it.stringValue() }
            assertEquals(listOf("isSet", "name", "scope", "valueType"), required.sorted())
            assertNotNull(schema.at("/properties/value"))
            assertNotNull(schema.at("/properties/updatedAt"))
        }

        @Test
        fun `clearing makes isSet false, an empty secret is 400, and another tenant has no value`() {
            assertEquals(200, call("PUT", "/api/v1/settings/Widgets.Register.ApiKey", body = mapOf("value" to secret)).status)
            assertEquals(400, call("PUT", "/api/v1/settings/Widgets.Register.ApiKey", body = mapOf("value" to "")).status)
            assertTrue(call("GET", "/api/v1/settings/Widgets.Register.ApiKey").body!!.get("isSet").booleanValue())
            assertFalse(call("GET", "/api/v1/settings/Widgets.Register.ApiKey", USER_B).body!!.get("isSet").booleanValue())
            assertEquals(204, call("DELETE", "/api/v1/settings/Widgets.Register.ApiKey").status)
            assertFalse(call("GET", "/api/v1/settings/Widgets.Register.ApiKey").body!!.get("isSet").booleanValue())
            assertEquals(
                204,
                call("DELETE", "/api/v1/settings/Widgets.Register.ApiKey").status,
                "clearing a value that is not set is no error",
            )
        }

        @Test
        fun `clearing a value that the cache does not know yet removes it and audits what was stored`() {
            val path = "/api/v1/settings/Widgets.Theme"
            assertEquals(200, call("PUT", path, body = mapOf("value" to "dark")).status)
            assertEquals(204, call("DELETE", path).status)
            assertFalse(call("GET", path).body!!.get("isSet").booleanValue())
            // Another instance writes the value: this one still remembers that there is none.
            store.set(SettingKey("Widgets.Theme", SettingLevel.TENANT, TENANT_A.id, null), JsonNodeFactory.instance.stringNode("blue"))
            jdbc.update("delete from eolent_outbox")

            val cleared = call("DELETE", path)

            assertEquals(204, cleared.status, cleared.text)
            assertFalse(call("GET", path).body!!.get("isSet").booleanValue())
            val entry = jdbc.queryForObject("select json from eolent_outbox where type = 'audit.entry.recorded'", String::class.java)!!
            val change =
                mapper
                    .readTree(entry)
                    .get("data")
                    .get("changes")
                    .get(0)
            assertEquals("blue", change.get("old").stringValue())
        }

        @Test
        fun `a setting that is not secret shows its value, a wrong type is 400, and a global setting is the host's`() {
            assertEquals("light", call("GET", "/api/v1/settings/Widgets.Theme").body!!.get("value").stringValue())
            val set = call("PUT", "/api/v1/settings/Widgets.Theme", body = mapOf("value" to "dark"))
            assertEquals("dark", set.body!!.get("value").stringValue())
            assertTrue(set.body.get("isSet").booleanValue())
            assertEquals("light", call("GET", "/api/v1/settings/Widgets.Theme", USER_B).body!!.get("value").stringValue())
            assertEquals(400, call("PUT", "/api/v1/settings/Widgets.Theme", body = mapOf("value" to 3)).status)
            assertEquals(404, call("GET", "/api/v1/settings/Widgets.Limit").status)
            assertEquals(404, call("GET", "/api/v1/settings/Widgets.Nope").status)
            assertEquals(403, call("GET", "/api/v1/host-settings").status)
            val limit = call("PUT", "/api/v1/host-settings/Widgets.Limit", OPERATOR, mapOf("value" to 25))
            assertEquals(25, limit.body!!.get("value").intValue())
            val hostSecret = call("PUT", "/api/v1/host-settings/Widgets.Register.ApiKey", OPERATOR, mapOf("value" to secret))
            assertEquals(200, hostSecret.status, hostSecret.text)
            assertFalse(secret in hostSecret.text)
            assertFalse(
                call("GET", "/api/v1/settings/Widgets.Register.ApiKey").body!!.get("isSet").booleanValue(),
                "the tenant level is unset",
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
