package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.GroupMappingCounts
import com.eolentislabs.eolent.identity.application.GroupMappingReports
import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.SightingKinds
import com.eolentislabs.eolent.identity.application.SightingUpdate
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The report of the mapping (hub spec/permissions.md section 2, Checking the mapping): what tokens carried over the last
 * 90 days, per mapped group, per group no row maps and for tokens without the groups claim.
 */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.auto-provision=true",
        "eolent.identity.sign-in.group-roles.tenant-roles[mapped-seen]=Clerk",
        "eolent.identity.sign-in.group-roles.tenant-roles[mapped-never]=Clerk",
        "eolent.identity.sign-in.group-roles.host-roles[ops]=Auditor",
        "eolent.identity.sign-in.principal-cache-duration=0s",
    ],
)
@AutoConfigureRestTestClient
class GroupMappingApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val recorder: GroupMappingRecorderService,
        private val sightings: GroupSightingStore,
        private val counts: GroupMappingCounts,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor by lazy { SqlVendor.of(dataSource) }
        private val start = Instant.now().epochSecond

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
            jdbc.update("delete from eolent_identity_group_sighting")
            recorder.forgetRecent()
        }

        private fun token(
            subject: String,
            groups: List<String>?,
        ): String {
            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(PROVIDER)
                    .subject(subject)
                    .issueTime(Date.from(Instant.ofEpochSecond(start)))
                    .expirationTime(Date.from(Instant.ofEpochSecond(start + 60)))
                    .claim("tenant_id", TENANT.toString())
                    .claim("email", "$subject@alpha.example")
                    .claim("email_verified", true)
                    .apply { groups?.let { claim("groups", it) } }
                    .build()
            return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
                .apply { sign(MACSigner("a test key of at least thirty-two bytes for HS256".toByteArray())) }
                .serialize()
        }

        private fun signIn(token: String): Int =
            client
                .get()
                .uri("/api/v1/me/access")
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
                .status
                .value()

        private fun report(token: String = tokens.issue(HOST_ADMIN)): Pair<Int, JsonNode?> {
            recorder.flush()
            val result =
                client
                    .method(HttpMethod.GET)
                    .uri("/api/v1/group-mapping")
                    .headers { it.setBearerAuth(token) }
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun row(
            body: JsonNode,
            group: String,
        ): JsonNode = body.get("rows").first { it.get("group").stringValue() == group }

        @Test
        fun `the report shows a mapped group and a group nothing maps, with when they were seen`() {
            assertEquals(200, signIn(token("p-${UUID.randomUUID()}", listOf("mapped-seen", "stray-group"))))
            val (status, body) = report()
            assertEquals(200, status)
            body!!
            assertEquals(90, body.get("windowDays").intValue())
            assertNotNull(body.get("since"))
            assertNotNull(row(body, "mapped-seen").get("lastSeenAt"), "a mapped group a token carried has a time")
            assertNull(row(body, "mapped-never").get("lastSeenAt"), "a mapped group no token carried has none")
            assertEquals("host", row(body, "ops").get("scope").stringValue())
            val unmapped =
                body
                    .get("unmappedGroups")
                    .values()
                    .asSequence()
                    .map { it.get("name").stringValue() }
                    .toList()
            assertTrue("stray-group" in unmapped, "a group no row maps is listed")
            assertTrue("mapped-seen" !in unmapped, "a mapped group is not listed as unmapped")
            assertEquals(false, body.get("unmappedTruncated").booleanValue())
        }

        @Test
        fun `the report counts tokens without the groups claim`() {
            assertEquals(200, signIn(token("p-${UUID.randomUUID()}", null)))
            val (_, body) = report()
            val none = body!!.get("tokensWithoutGroups")
            assertEquals("groups", none.get("claim").stringValue())
            assertTrue(none.get("count").longValue() >= 1)
            assertNotNull(none.get("lastSeenAt"))
        }

        @Test
        fun `the report is a host operation`() {
            val (status, _) = report(tokens.issue(ADMIN))
            assertEquals(403, status, "a tenant principal does not read it")
        }

        @Test
        fun `holders and tenants without the role are counted tenant by tenant`() {
            val clerk = role("Clerk")
            val subject = "p-${UUID.randomUUID()}"
            // The user holds the role from the mapping (a token of the sign-in), so one holder.
            assertEquals(200, signIn(token(subject, listOf("mapped-seen"))))
            val reports =
                GroupMappingReports(
                    sightings,
                    counts,
                    mapOf("mapped-seen" to "Clerk", "ghost" to "Ghost"),
                    emptyMap(),
                    "groups",
                    null,
                    ActiveTenantList { listOf(TENANT) },
                    Clock.systemUTC(),
                )
            val rows = reports.get().rows.associateBy { it.group }
            assertEquals(1, rows.getValue("mapped-seen").holders, "from the mapping, in the tenant of the token ($clerk)")
            assertEquals(0, rows.getValue("mapped-seen").tenantsWithoutRole)
            assertEquals(0, rows.getValue("ghost").holders)
            assertEquals(1, rows.getValue("ghost").tenantsWithoutRole, "the tenant has no role of that name")
        }

        @Test
        fun `more than 200 unmapped names are cut and the report says so`() {
            sightings.upsert((1..205).map { SightingUpdate(SightingKinds.GROUP, "g-$it", 1, true) }, Instant.now())
            val (_, body) = report()
            assertEquals(200, body!!.get("unmappedGroups").size())
            assertEquals(true, body.get("unmappedTruncated").booleanValue())
        }

        @Test
        fun `rows nobody touched for 90 days are dropped, the start of recording is not`() {
            val old = Instant.now().minusSeconds(91L * 24 * 3600)
            sightings.ensureSince(old)
            sightings.upsert(listOf(SightingUpdate(SightingKinds.GROUP, "old-group", 1, true)), old)
            sightings.upsert(listOf(SightingUpdate(SightingKinds.GROUP, "fresh-group", 1, true)), Instant.now())
            assertEquals(1, sightings.prune(Instant.now().minusSeconds(90L * 24 * 3600)))
            val kinds = sightings.list().map { it.name }.toSet()
            assertTrue("old-group" !in kinds && "fresh-group" in kinds)
            assertEquals(old.toEpochMilli() / 1000, sightings.ensureSince(Instant.now()).toEpochMilli() / 1000)
        }

        private fun role(name: String): String {
            val spec = client.method(HttpMethod.POST).uri("/api/v1/roles").headers { it.setBearerAuth(tokens.issue(ADMIN)) }
            val body = spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(mapOf("name" to name)))
            return mapper.readTree(body.exchange().returnResult(String::class.java).responseBody!!).get("id").stringValue()
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
