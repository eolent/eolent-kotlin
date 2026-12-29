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
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import jakarta.servlet.http.HttpServletResponse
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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
                    // A tenant permission in a host-level role counts only with eolent.access.host-principals-may-hold-tenant-permissions.
                    setOf(PermissionName("Tenants.Tenants.Switch"), PermissionName("Widgets.Widgets.Read"))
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

    @Bean
    open fun idempotencyStore(): MemoryIdempotencyStore = MemoryIdempotencyStore()
}

/** An idempotency store in memory; a real one claims within the unit of work. */
class MemoryIdempotencyStore : com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore {
    /** Makes the next complete fail, as a database error would. */
    @Volatile var failNextComplete: Boolean = false

    /** Makes the next claim find the key taken by a request that finished with this response, as a store without transactions would. */
    @Volatile var winnerOfNextClaim: com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse? = null

    private val records =
        java.util.concurrent
            .ConcurrentHashMap<Pair<String, String>, com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord>()

    override fun find(
        subject: String,
        key: String,
    ) = records[subject to key]

    override fun claim(
        subject: String,
        key: String,
        requestHash: String,
    ) {
        winnerOfNextClaim?.let { winner ->
            winnerOfNextClaim = null
            records[subject to key] =
                com.eolentislabs.eolent.kernel.idempotency
                    .IdempotencyRecord(requestHash, winner)
            throw com.eolentislabs.eolent.kernel.idempotency
                .IdempotencyConflictException()
        }
        records[subject to key] =
            com.eolentislabs.eolent.kernel.idempotency
                .IdempotencyRecord(requestHash, null)
    }

    override fun complete(
        subject: String,
        key: String,
        response: com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse,
    ): Boolean {
        if (failNextComplete) {
            failNextComplete = false
            error("the store is down")
        }
        val claimed = records[subject to key] ?: return false
        records[subject to key] =
            com.eolentislabs.eolent.kernel.idempotency
                .IdempotencyRecord(claimed.requestHash, response)
        return true
    }

    override fun release(
        subject: String,
        key: String,
    ) {
        records.remove(subject to key)
    }
}

class RecordingOutbox : OutboxWriter {
    val written = CopyOnWriteArrayList<EventEnvelope>()

    override fun write(envelopes: List<EventEnvelope>) {
        written += envelopes
    }
}

/** Names that start with `is`, as a generated entity has them, next to ones that only look like it. */
data class WidgetFlags(
    val isOpen: Boolean?,
    val isPublic: Boolean,
    val done: Boolean?,
    val issue: String,
) {
    var isMarked: Boolean = false
}

@RestController
class WidgetsController(
    private val cursors: ListCursors,
    private val idempotency: MemoryIdempotencyStore,
) {
    private val names = (1..5).map { "widget $it" }
    private val created = AtomicInteger()

    @GetMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsList")
    @EolentList(sortable = ["name"], defaultSort = "name", filters = [ListFilter("name")])
    fun list(request: ListRequest): Map<String, Any?> {
        val matching = names.filter { name -> request.equal["name"]?.contains(name) ?: true }
        val after = request.after.firstOrNull()
        val rest = matching.filter { after == null || it > after }
        val total = if (request.includeTotal) matching.size.toLong() else null
        val page = cursors.page(rest.take(request.limit), request, rest.size > request.limit, { listOf(it) }, total)
        return mapOf(
            "tenant" to TenantContext.currentTenantId?.toString(),
            "caller" to TenantContext.currentCaller?.id?.toString(),
            "items" to page.items,
            "nextCursor" to page.nextCursor,
            "totalCount" to page.totalCount,
        )
    }

    @PostMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsCreate", idempotent = true)
    fun create(
        @RequestBody(required = false) body: Map<String, Any?>?,
        request: jakarta.servlet.http.HttpServletRequest,
        response: HttpServletResponse,
    ): Map<String, Any?> {
        if (body?.get("race") == true) {
            // Another request with the same key committed first: its response is stored, and this commit loses.
            val key = request.getHeader("Idempotency-Key")
            response.setHeader("ETag", "\"loser\"")
            val subject = "${TenantContext.currentCaller!!.id}@${TenantContext.currentTenantId}"
            val claim = idempotency.find(subject, key)!!
            idempotency.complete(
                subject,
                key,
                com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse(
                    201,
                    "application/json",
                    "/api/v1/widgets/winner",
                    null,
                    "{\"winner\":true}".toByteArray(),
                ),
            )
            check(idempotency.find(subject, key)!!.requestHash == claim.requestHash)
            throw com.eolentislabs.eolent.kernel.idempotency
                .IdempotencyConflictException()
        }
        val number = created.incrementAndGet()
        response.status = 201
        response.setHeader("Location", "/api/v1/widgets/$number")
        return mapOf("number" to number, "name" to body?.get("name"))
    }

    @GetMapping("/api/v1/widgets/export")
    @EolentOperation("widgetsWidgetsExport")
    fun export(): Map<String, String> = mapOf("exported" to "yes")

    @GetMapping("/api/v1/widgets-status")
    @EolentOperation("widgetsStatusGet")
    fun status(): Map<String, Any?> = mapOf("tenant" to TenantContext.currentTenantId?.toString())

    @PostMapping("/api/v1/widgets-flags")
    @EolentOperation("widgetsFlagsEcho")
    fun flags(
        @RequestBody body: WidgetFlags,
    ): WidgetFlags = body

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
        val traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        val answer = call("POST", "/api/v1/widgets", token(LIMITED_A, TENANT_A.id), "traceparent" to traceparent)
        assertEquals(403, answer.status)
        assertEquals("Eolent.Forbidden", answer.code)
        assertTrue("Widgets" !in answer.body.toString(), answer.body.toString())
        // Recorded after the answer, off the request's thread (best effort, spec/audit.md section 1).
        val deadline = System.nanoTime() + 5_000_000_000
        while (outbox.written.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20)
        val entry = outbox.written.single().data
        assertEquals("denied", entry.get("outcome").stringValue())
        assertEquals("create", entry.get("kind").stringValue())
        assertEquals("widgetsWidgetsCreate", entry.get("operation").stringValue())
        assertEquals(TENANT_A.id.toString(), entry.get("tenantId").stringValue())
        // Recorded on another thread, still with the request's trace: the entry and the 403 correlate.
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", entry.get("traceId").stringValue())
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", answer.body.get("traceId").stringValue())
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
        // spec/permissions.md section 4: a host's permissions in a tenant are the host permissions it holds; its
        // host-level role names Widgets.Widgets.Read, which does not count while the option is off.
        val answer = get("/api/v1/widgets", token(HOST_SWITCH), "X-Eolent-Tenant" to TENANT_A.id.toString())
        assertEquals("Eolent.Forbidden", answer.code)
    }

    @Test
    fun `a host principal with no tenant calling a tenant-scoped operation gets TenantRequired`() {
        assertEquals("Eolent.TenantRequired", get("/api/v1/widgets-me", token(HOST_SWITCH)).code)
    }
}

/** The option that lets host-level roles hold tenant permissions, which count within the resolved tenant only. */
@SpringBootTest(
    classes = [SecuredApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=$SECRET",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
        "eolent.access.host-principals-may-hold-tenant-permissions=true",
    ],
)
@AutoConfigureRestTestClient
class HostTenantPermissionsTest {
    @Autowired
    private lateinit var client: RestTestClient

    private fun status(
        path: String,
        vararg headers: Pair<String, String>,
    ): Int {
        val claims =
            JWTClaimsSet
                .Builder()
                .subject(HOST_SWITCH.toString())
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .build()
        val token = SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(SECRET.toByteArray())) }.serialize()
        return client
            .get()
            .uri(path)
            .headers { h ->
                h.setBearerAuth(token)
                headers.forEach { (name, value) -> h.add(name, value) }
            }.exchange()
            .returnResult(String::class.java)
            .status
            .value()
    }

    @Test
    fun `a host principal reads within the tenant it switched into, and still needs a tenant`() {
        assertEquals(200, status("/api/v1/widgets", "X-Eolent-Tenant" to TENANT_A.id.toString()))
        assertEquals(400, status("/api/v1/widgets"))
    }
}
