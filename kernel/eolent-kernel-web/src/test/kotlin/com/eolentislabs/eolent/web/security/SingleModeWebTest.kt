package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.manifest.ManifestOptions
import com.eolentislabs.eolent.kernel.manifest.ManifestPermission
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.web.DiscoveredModules
import com.eolentislabs.eolent.web.EolentProperties
import com.eolentislabs.eolent.web.ModuleDiscovery
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SINGLE_SECRET = "a test key of at least thirty-two bytes for HS256"
private const val BUILT_IN = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"
private const val USER = "2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40"

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(WidgetsController::class)
open class SingleApplication : SingleBeans()

/** A host without a tenants module and without a tenant directory of its own. */
open class SingleBeans {
    @Bean
    open fun idempotencyStore(): MemoryIdempotencyStore = MemoryIdempotencyStore()

    /** The test modules without the tenants module, with one operation of the widgets made a host-only one. */
    @Bean
    open fun modules(): DiscoveredModules {
        val found = ModuleDiscovery.discover()
        val manifests =
            found.manifests.filter { it.name != "tenants" }.map { manifest ->
                if (manifest.name != "widgets") return@map manifest
                manifest.copy(
                    permissions = manifest.permissions + ManifestPermission(HOST, scope = ManifestPermission.Scope.HOST),
                    operations =
                        manifest.operations.map {
                            if (it.operationId == "widgetsStatusGet") it.copy(permission = HOST) else it
                        },
                )
            }
        return DiscoveredModules(manifests, found.messages)
    }

    private companion object {
        const val HOST = "Widgets.Widgets.Operate"
    }
}

@SpringBootTest(
    classes = [SingleApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=$SINGLE_SECRET",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
        "eolent.tenancy.mode=single",
        "eolent.tenancy.built-in-tenant-id=$BUILT_IN",
    ],
)
@AutoConfigureRestTestClient
class SingleModeWebTest {
    @Autowired
    private lateinit var client: RestTestClient

    private val mapper = JsonMapper.builder().build()

    private fun token(vararg claims: Pair<String, Any>): String {
        val set = JWTClaimsSet.Builder().subject(USER).expirationTime(Date.from(Instant.now().plusSeconds(300)))
        claims.forEach { (name, value) -> set.claim(name, value) }
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), set.build())
            .apply { sign(MACSigner(SINGLE_SECRET.toByteArray())) }
            .serialize()
    }

    private fun get(
        path: String,
        token: String?,
        tenantHeader: String? = null,
    ): Pair<Int, tools.jackson.databind.JsonNode> {
        val result =
            client
                .get()
                .uri(path)
                .headers { h ->
                    token?.let { h.setBearerAuth(it) }
                    tenantHeader?.let { h.add("X-Eolent-Tenant", it) }
                }.exchange()
                .returnResult(String::class.java)
        return result.status.value() to mapper.readTree(result.responseBody ?: "{}")
    }

    @Test
    fun `a host-only operation is not offered, 404 to a tenant principal and 401 without a token`() {
        val (status, body) = get("/api/v1/widgets-status", token())
        assertEquals(404, status)
        assertEquals("Eolent.NotFound", body.get("code").stringValue())
        assertEquals(401, get("/api/v1/widgets-status", null).first)
    }

    @Test
    fun `the description leaves host-only operations out`() {
        val (status, body) = get("/openapi/v1.json", null)
        assertEquals(200, status)
        val paths = body.get("paths")
        assertNull(paths.get("/api/v1/widgets-status"))
        assertNotNull(paths.get("/api/v1/widgets"))
    }

    @Test
    fun `the tenants module and host-level tenant permissions are refused`() {
        val single = TenancyOptions(mode = TenancyMode.SINGLE, builtInTenantId = UUID.fromString(BUILT_IN))
        val security = EolentSecurityAutoConfiguration()
        val all = ModuleSet.of(ModuleDiscovery.discover().manifests, ManifestOptions())
        val without = ModuleSet.of(all.manifests.filter { it.name != "tenants" }, ManifestOptions())
        assertFailsWith<IllegalStateException> { security.eolentSingleTenancyCheck(single, all, EolentProperties()) }
        val holding = EolentProperties(access = EolentProperties.Access(hostPrincipalsMayHoldTenantPermissions = true))
        assertFailsWith<IllegalStateException> { security.eolentSingleTenancyCheck(single, without, holding) }
        security.eolentSingleTenancyCheck(single, without, EolentProperties())
    }

    @Test
    fun `the deprecated fixed tenant, bound from its property, is refused in a single deployment`() {
        val bound =
            Binder(
                MapConfigurationPropertySource(
                    mapOf(
                        "eolent.tenancy.mode" to "single",
                        "eolent.tenancy.built-in-tenant-id" to BUILT_IN,
                        "eolent.tenancy.fixed-tenant-id" to BUILT_IN,
                    ),
                ),
            ).bind("eolent", EolentProperties::class.java).get()
        val refusal = assertFailsWith<IllegalArgumentException> { EolentSecurityAutoConfiguration().eolentTenancyOptions(bound) }
        assertTrue("fixed-tenant-id" in refusal.message.orEmpty(), refusal.message)
    }

    @Test
    fun `a token with or without the built-in tenant acts in it, and the tenant header is ignored`() {
        for (token in listOf(token(), token("tenant_id" to BUILT_IN), token("principal_type" to "user"))) {
            for (header in listOf(null, "not a uuid", UUID.randomUUID().toString())) {
                val (status, body) = get("/api/v1/widgets-me", token, header)
                assertEquals(200, status, body.toString())
                assertEquals(USER, body.get("caller").stringValue())
            }
        }
    }

    @Test
    fun `a token naming another tenant, an empty one or a host type is 401`() {
        for (token in listOf(
            token("tenant_id" to UUID.randomUUID().toString()),
            token("tenant_id" to ""),
            token("tenant_id" to 7),
            token("principal_type" to "host"),
        )) {
            val (status, body) = get("/api/v1/widgets-me", token)
            assertEquals(401, status)
            assertEquals("Eolent.Unauthenticated", body.get("code").stringValue())
        }
    }
}
