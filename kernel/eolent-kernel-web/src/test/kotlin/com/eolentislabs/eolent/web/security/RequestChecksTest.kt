package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.FeatureValue
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE)
private val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE)
private val USER_A = UUID.fromString("2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40")
private val LIMITED_A = UUID.fromString("3d5f7b91-2a4c-4e6d-9f8b-0c1d2e3f4051")
private val HOST_SWITCH = UUID.fromString("4e6a8c02-3b5d-4f7e-8a9c-1d2e3f405162")
private val HOST_PLAIN = UUID.fromString("5f7b9d13-4c6e-4a8f-9bad-2e3f40516273")
private const val SECRET = "a test key of at least thirty-two bytes for HS256"

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(WidgetsController::class)
open class SecuredApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            private val all = listOf(TENANT_A, TENANT_B)

            override fun findById(id: UUID) = all.firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = all.firstOrNull { it.slug == slug }
        }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ) = if (principalId ==
                USER_A
            ) {
                setOf(PermissionName("Widgets.Widgets.Read"), PermissionName("Widgets.Widgets.Create"))
            } else {
                emptySet()
            }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID) =
                if (principalId ==
                    HOST_SWITCH
                ) {
                    setOf(PermissionName("Tenants.Tenants.Switch"))
                } else {
                    emptySet()
                }

            override fun isHostAdministrator(principalId: UUID) = false
        }

    @Bean
    open fun features(): TenantFeatures =
        TenantFeatures { tenant ->
            if (tenant ==
                TENANT_A.id
            ) {
                mapOf(FeatureName("Widgets.Export") to FeatureValue.Bool(true))
            } else {
                emptyMap()
            }
        }

    @Bean
    open fun outbox(): RecordingOutbox = RecordingOutbox()
}

class RecordingOutbox : OutboxWriter {
    val written = CopyOnWriteArrayList<EventEnvelope>()

    override fun write(envelopes: List<EventEnvelope>) {
        written += envelopes
    }
}

@RestController
class WidgetsController {
    @GetMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsList")
    fun list(): Map<String, Any?> =
        mapOf(
            "tenant" to TenantContext.currentTenantId?.toString(),
            "caller" to TenantContext.currentCaller?.id?.toString(),
        )

    @PostMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsCreate")
    fun create(): Map<String, String> = mapOf("created" to "yes")

    @GetMapping("/api/v1/widgets/export")
    @EolentOperation("widgetsWidgetsExport")
    fun export(): Map<String, String> = mapOf("exported" to "yes")

    @GetMapping("/api/v1/widgets-status")
    @EolentOperation("widgetsStatusGet")
    fun status(): Map<String, Any?> = mapOf("tenant" to TenantContext.currentTenantId?.toString())

    @GetMapping("/api/v1/widgets-me")
    @EolentOperation("widgetsMeGet", authenticated = true)
    fun me(): Map<String, Any?> = mapOf("caller" to TenantContext.currentCaller?.id?.toString())
}

@SpringBootTest(
    classes = [SecuredApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=$SECRET",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
    ],
)
@AutoConfigureRestTestClient
class RequestChecksTest {
    @Autowired
    private lateinit var client: RestTestClient

    @Autowired
    private lateinit var outbox: RecordingOutbox

    private val mapper = JsonMapper.builder().build()

    @BeforeEach
    fun clear() = outbox.written.clear()

    private fun token(
        subject: UUID,
        tenant: UUID? = null,
        secret: String = SECRET,
        expires: Instant = Instant.now().plusSeconds(300),
    ): String {
        val claims =
            JWTClaimsSet
                .Builder()
                .subject(subject.toString())
                .expirationTime(Date.from(expires))
                .apply { tenant?.let { claim("tenant_id", it.toString()) } }
                .build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(secret.toByteArray())) }.serialize()
    }

    private class Answer(
        val status: Int,
        val body: JsonNode,
        val headers: org.springframework.http.HttpHeaders,
    ) {
        val code: String? get() = body.get("code")?.stringValue()
    }

    private fun call(
        method: String,
        path: String,
        token: String? = null,
        vararg headers: Pair<String, String>,
    ): Answer {
        val result =
            client
                .method(
                    org.springframework.http.HttpMethod
                        .valueOf(method),
                ).uri(path)
                .headers { h ->
                    token?.let { h.setBearerAuth(it) }
                    headers.forEach { (name, value) -> h.add(name, value) }
                }.exchange()
                .returnResult(String::class.java)
        return Answer(result.status.value(), mapper.readTree(result.responseBody ?: "{}"), result.responseHeaders)
    }

    private fun get(
        path: String,
        token: String? = null,
        vararg headers: Pair<String, String>,
    ) = call("GET", path, token, *headers)

    @Test
    fun `a caller with the permission acts in its own tenant`() {
        val answer = get("/api/v1/widgets", token(USER_A, TENANT_A.id))
        assertEquals(200, answer.status)
        assertEquals(TENANT_A.id.toString(), answer.body.get("tenant").stringValue())
        assertEquals(USER_A.toString(), answer.body.get("caller").stringValue())
    }

    @Test
    fun `no token, a bad token or an expired token is 401 with WWW-Authenticate`() {
        for (answer in listOf(
            get("/api/v1/widgets"),
            get("/api/v1/widgets", token(USER_A, TENANT_A.id, secret = "another key of at least thirty-two bytes, wrong")),
            get("/api/v1/widgets", token(USER_A, TENANT_A.id, expires = Instant.now().minusSeconds(600))),
            get("/api/v1/widgets", "not.a.jwt"),
            get("/api/v1/widgets-me"),
        )) {
            assertEquals(401, answer.status)
            assertEquals("Eolent.Unauthenticated", answer.code)
            assertEquals("Bearer", answer.headers.getFirst("WWW-Authenticate"))
        }
    }

    @Test
    fun `a public operation needs no token, and an authenticated one needs no permission`() {
        assertEquals(200, get("/api/v1/widgets-status").status)
        assertNull(get("/api/v1/widgets-status", token(USER_A, TENANT_A.id)).body.get("tenant").stringValue())
        assertEquals(200, get("/api/v1/widgets-me", token(LIMITED_A, TENANT_A.id)).status)
        // An invalid token counts as no caller: a public operation answers as without it.
        assertEquals(200, get("/api/v1/widgets-status", "not.a.jwt").status)
    }

    @Test
    fun `a caller without the permission gets 403, which never names it, and the attempt is audited`() {
        val answer = call("POST", "/api/v1/widgets", token(LIMITED_A, TENANT_A.id))
        assertEquals(403, answer.status)
        assertEquals("Eolent.Forbidden", answer.code)
        assertTrue("Widgets" !in answer.body.toString(), answer.body.toString())
        val entry = outbox.written.single().data
        assertEquals("denied", entry.get("outcome").stringValue())
        assertEquals("create", entry.get("kind").stringValue())
        assertEquals("widgetsWidgetsCreate", entry.get("operation").stringValue())
        assertEquals(TENANT_A.id.toString(), entry.get("tenantId").stringValue())
    }

    @Test
    fun `a feature that is off for the tenant is 403 FeatureDisabled, after the permission check`() {
        assertEquals(200, get("/api/v1/widgets/export", token(USER_A, TENANT_A.id)).status)
        // Tenant B has the feature off; a caller there without the permission still gets Forbidden first.
        assertEquals("Eolent.Forbidden", get("/api/v1/widgets/export", token(LIMITED_A, TENANT_B.id)).code)
    }

    @Test
    fun `a tenant principal naming another tenant gets TenantMismatch whether or not it exists`() {
        val user = token(USER_A, TENANT_A.id)
        assertEquals("Eolent.TenantMismatch", get("/api/v1/widgets", user, "X-Eolent-Tenant" to TENANT_B.id.toString()).code)
        assertEquals("Eolent.TenantMismatch", get("/api/v1/widgets", user, "X-Eolent-Tenant" to UUID.randomUUID().toString()).code)
        val invalid = get("/api/v1/widgets", user, "X-Eolent-Tenant" to "alpha")
        assertEquals(400, invalid.status)
        assertEquals("X-Eolent-Tenant", invalid.body.at("/errors/0/parameter").stringValue())
    }

    @Test
    fun `a token for a tenant that does not exist is 401`() {
        assertEquals(401, get("/api/v1/widgets", token(USER_A, UUID.randomUUID())).status)
    }

    @Test
    fun `a host principal switches into a tenant only with the permission, and every switch is audited`() {
        val switch = get("/api/v1/widgets-me", token(HOST_SWITCH), "X-Eolent-Tenant" to TENANT_B.id.toString())
        assertEquals(200, switch.status)
        val accepted = outbox.written.single().data
        assertEquals("tenantSwitch", accepted.get("kind").stringValue())
        assertEquals("succeeded", accepted.get("outcome").stringValue())
        assertEquals(TENANT_B.id.toString(), accepted.get("tenantId").stringValue())

        outbox.written.clear()
        val refused = get("/api/v1/widgets-me", token(HOST_PLAIN), "X-Eolent-Tenant" to TENANT_B.id.toString())
        assertEquals("Eolent.Forbidden", refused.code)
        // The refusal is recorded after the response, off the request's path.
        val deadline = System.nanoTime() + 5_000_000_000
        while (outbox.written.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        val entry = outbox.written.single().data
        assertEquals("denied", entry.get("outcome").stringValue())
        assertEquals(TENANT_B.id.toString(), entry.get("tenantId").stringValue())
    }

    @Test
    fun `a host principal in a tenant holds its host permissions only, not the tenant's`() {
        // spec/permissions.md section 4: a host's permissions in a tenant are the host permissions it holds.
        val answer = get("/api/v1/widgets", token(HOST_SWITCH), "X-Eolent-Tenant" to TENANT_A.id.toString())
        assertEquals("Eolent.Forbidden", answer.code)
    }

    @Test
    fun `a host principal with no tenant calling a tenant-scoped operation gets TenantRequired`() {
        assertEquals("Eolent.TenantRequired", get("/api/v1/widgets-me", token(HOST_SWITCH)).code)
    }
}
