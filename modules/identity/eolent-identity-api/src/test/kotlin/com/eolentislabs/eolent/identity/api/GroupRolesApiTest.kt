package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.GroupRoleSettings
import com.eolentislabs.eolent.identity.application.GroupRoles
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.application.UserRules
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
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
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Assignments from groups (hub spec/permissions.md section 2): the groups of a token decide the roles they map to. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.auto-provision=true",
        "eolent.identity.sign-in.group-roles.tenant-roles[clerks]=Clerk",
        "eolent.identity.sign-in.group-roles.tenant-roles[admins]=@administrator",
        // Every token is reconciled against the database, so the tests see each step.
        "eolent.identity.sign-in.principal-cache-duration=0s",
    ],
)
@AutoConfigureRestTestClient
class GroupRolesApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val stores: IdentityStores,
        private val unitOfWork: UnitOfWork,
        private val rules: UserRules,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor by lazy { SqlVendor.of(dataSource) }
        private val start = Instant.now().epochSecond

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
            jdbc.update("update eolent_identity_principal set group_roles = null, groups_issued_at = null")
        }

        /** A token of the identity provider with [groups] (null: no groups claim), issued at [issuedAt], living [lifetime] seconds. */
        private fun token(
            subject: String,
            groups: Any?,
            issuedAt: Long = start,
            lifetime: Long = 60,
            withIat: Boolean = true,
        ): String {
            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer(PROVIDER)
                    .subject(subject)
                    .expirationTime(Date.from(Instant.ofEpochSecond(issuedAt + lifetime)))
                    .claim("tenant_id", TENANT.toString())
                    .claim("email", "$subject@alpha.example")
                    .claim("email_verified", true)
                    .apply {
                        if (withIat) issueTime(Date.from(Instant.ofEpochSecond(issuedAt)))
                        groups?.let { claim("groups", it) }
                    }.build()
            return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
                .apply { sign(MACSigner("a test key of at least thirty-two bytes for HS256".toByteArray())) }
                .serialize()
        }

        private fun access(token: String): Int =
            client
                .get()
                .uri("/api/v1/me/access")
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
                .status
                .value()

        private fun call(
            method: String,
            path: String,
            body: Any? = null,
        ): JsonNode? {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(ADMIN)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun role(name: String): String = call("POST", "/api/v1/roles", mapOf("name" to name))!!.get("id").stringValue()

        private fun administratorRole(): String =
            call("GET", "/api/v1/roles")!!
                .get("items")
                .first { it.get("isAdministrator").booleanValue() }
                .get("id")
                .stringValue()

        private fun userOf(subject: String): String =
            checkNotNull(
                jdbc.queryForObject(
                    "select id from eolent_identity_principal where subject = ?",
                    { rs, _ -> vendor.uuid(rs, "id") },
                    subject,
                ),
            ).toString()

        private fun roles(user: String): List<String> =
            call("GET", "/api/v1/users/$user")!!
                .get("roleIds")
                .values()
                .asSequence()
                .map {
                    it.stringValue()
                }.toList()

        private fun person(): String = "p-${UUID.randomUUID()}"

        @Test
        fun `a mapped group gives the role and a later token without it takes it`() {
            val clerk = role("Clerk")
            val subject = person()
            assertEquals(200, access(token(subject, listOf("clerks", "unmapped"))))
            val user = userOf(subject)
            assertEquals(listOf(clerk), roles(user))
            assertEquals(200, access(token(subject, emptyList<String>(), issuedAt = start + 1)))
            assertEquals(emptyList(), roles(user), "an empty groups claim is a real answer: in no group")
        }

        @Test
        fun `an agent token of a principal-id issuer is never reconciled as the user it names`() {
            role("Clerk")
            val subject = person()
            access(token(subject, emptyList<String>()))
            val user = userOf(subject)
            val claims =
                JWTClaimsSet
                    .Builder()
                    .issuer("urn:eolent:own-token-issuer")
                    .subject(user)
                    .issueTime(Date.from(Instant.ofEpochSecond(start + 1)))
                    .expirationTime(Date.from(Instant.ofEpochSecond(start + 61)))
                    .claim("tenant_id", TENANT.toString())
                    .claim("principal_type", "agent")
                    .claim("on_behalf_of", ADMIN.id.toString())
                    .claim("groups", listOf("clerks"))
                    .build()
            val agent =
                SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims)
                    .apply { sign(MACSigner("a test key of at least thirty-two bytes for HS256".toByteArray())) }
                    .serialize()
            access(agent)
            assertEquals(emptyList(), roles(user))
        }

        @Test
        fun `a token without the groups claim removes nothing`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks")))
            val user = userOf(subject)
            assertEquals(200, access(token(subject, null, issuedAt = start + 1)))
            assertEquals(listOf(clerk), roles(user))
        }

        @Test
        fun `a token issued no later than the last one reconciled changes nothing`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks"), issuedAt = start + 2))
            val user = userOf(subject)
            access(token(subject, emptyList<String>(), issuedAt = start + 3))
            assertEquals(emptyList(), roles(user))
            assertEquals(200, access(token(subject, listOf("clerks"), issuedAt = start + 3)), "the same iat")
            assertEquals(200, access(token(subject, listOf("clerks"), issuedAt = start + 2)), "an earlier iat")
            assertEquals(emptyList(), roles(user), "an older token never restores a removed role")
            access(token(subject, listOf("clerks"), issuedAt = start + 4))
            assertEquals(listOf(clerk), roles(user))
        }

        @Test
        fun `a role given by hand stays when the group goes, and the group no longer takes it`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks")))
            val user = userOf(subject)
            call("PUT", "/api/v1/users/$user/roles/$clerk")
            access(token(subject, emptyList<String>(), issuedAt = start + 1))
            assertEquals(listOf(clerk), roles(user))
        }

        @Test
        fun `with the memory on, a newer token with the same roles still moves the claim on`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks")))
            val user = UUID.fromString(userOf(subject))
            val remembering =
                GroupRoles(
                    stores,
                    unitOfWork,
                    rules,
                    GroupRoleSettings(mapOf("clerks" to "Clerk")),
                    Clock.systemUTC(),
                    Duration.ofSeconds(30),
                )
            TenantContext.inTenant(TENANT) {
                remembering.reconcile(user, listOf("clerks"), start + 1)
                remembering.reconcile(user, listOf("clerks"), start + 3)
                // Older than the last token seen: it must not take the role.
                remembering.reconcile(user, emptyList(), start + 2)
            }
            assertEquals(listOf(clerk), roles(user.toString()))
        }

        @Test
        fun `a mapped role created after the first sign-in is given with the next newer token`() {
            val subject = person()
            access(token(subject, listOf("clerks")))
            val user = userOf(subject)
            assertEquals(emptyList(), roles(user), "the tenant has no Clerk role yet")
            val clerk = role("Clerk")
            access(token(subject, listOf("clerks"), issuedAt = start + 1))
            assertEquals(listOf(clerk), roles(user), "the same groups, but they resolve to a role now")
        }

        @Test
        fun `a role taken by hand stays taken until the groups change`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks")))
            val user = userOf(subject)
            call("DELETE", "/api/v1/users/$user/roles/$clerk")
            access(token(subject, listOf("clerks"), issuedAt = start + 1))
            assertEquals(emptyList(), roles(user), "the same groups in a newer token are not reconciled again")
            access(token(subject, emptyList<String>(), issuedAt = start + 2))
            access(token(subject, listOf("clerks"), issuedAt = start + 3))
            assertEquals(listOf(clerk), roles(user), "the groups changed: reconciled")
        }

        @Test
        fun `a role held by hand that the groups also call for is not reported as given`() {
            val clerk = role("Clerk")
            val subject = person()
            access(token(subject, emptyList<String>()))
            val user = userOf(subject)
            call("PUT", "/api/v1/users/$user/roles/$clerk")
            access(token(subject, listOf("clerks"), issuedAt = start + 1))
            dispatcher.dispatchDue()
            val fromGroups =
                jdbc
                    .queryForList("select entry from eolent_audit_entry where entry like ?", String::class.java, "%x-group%")
                    .filterNotNull()
                    .filter { user in it }
            assertEquals(emptyList(), fromGroups, "nothing the user holds changed")
            access(token(subject, emptyList<String>(), issuedAt = start + 2))
            assertEquals(listOf(clerk), roles(user))
        }

        @Test
        fun `a removal from the administrators group applies to the last active administrator too`() {
            val admin = administratorRole()
            val subject = person()
            access(token(subject, listOf("admins")))
            val user = userOf(subject)
            assertEquals(listOf(admin), roles(user))
            // The seeded administrator cannot act: the person from the group is the tenant's only active administrator.
            jdbc.update("update eolent_identity_principal set status = 'disabled' where id = ?", vendor.uuid(ADMIN.id))
            try {
                assertEquals(200, access(token(subject, listOf("clerks"), issuedAt = start + 1)))
                assertEquals(
                    emptyList(),
                    jdbc.queryForList(
                        "select role_id from eolent_identity_role_assignment where principal_id = ?",
                        vendor.uuid(UUID.fromString(user)),
                    ),
                )
            } finally {
                jdbc.update("update eolent_identity_principal set status = 'active' where id = ?", vendor.uuid(ADMIN.id))
            }
        }

        @Test
        fun `a change from groups is audited with a system actor that names the groups`() {
            role("Clerk")
            val subject = person()
            access(token(subject, listOf("clerks")))
            dispatcher.dispatchDue()
            val entry =
                jdbc
                    .queryForList(
                        "select entry from eolent_audit_entry where entry like ?",
                        String::class.java,
                        "%x-group%",
                    ).filterNotNull()
            assertTrue(
                entry.any {
                    """"x-component":"identity.group-roles"""" in it && """"type":"system"""" in it &&
                        """"x-group":"clerks"""" in it
                },
                entry.toString(),
            )
        }

        @Test
        fun `groups that are not an array of strings, no iat or a long life are refused`() {
            role("Clerk")
            assertEquals(401, access(token(person(), "clerks")))
            assertEquals(401, access(token(person(), listOf("clerks", 7))))
            assertEquals(401, access(token(person(), listOf("clerks"), withIat = false)))
            assertEquals(401, access(token(person(), listOf("clerks"), lifetime = 3600)))
            assertEquals(200, access(token(person(), null, lifetime = 3600)), "without groups the lifetime is the provider's")
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
