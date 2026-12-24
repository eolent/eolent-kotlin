package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.infrastructure.JdbcExternalSubjects
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.DiscoveredModules
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A host whose grants are the identity module's own, so the external source is the one in use. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class ExternalGrantsTestApplication {
    // The identity module declares an Everyone permission, as the people picker will (see EveryoneTestApplication).
    @Bean
    open fun everyoneTestModules(): DiscoveredModules = modulesWithPeopleRead()
}

/** A company's permission service, in the test: who may do which verb on which resource, or failing on purpose. */
private object PermissionService {
    val allowed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The tenant each subject was last asked with ("" for none). */
    val tenants: MutableMap<String, String> = ConcurrentHashMap()

    @Volatile
    var failing: Boolean = false

    /** How many questions the service has been asked. */
    val calls: AtomicInteger = AtomicInteger()

    val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/check") { exchange ->
                val query =
                    exchange.requestURI.rawQuery
                        .split('&')
                        .associate { part -> part.substringBefore('=') to URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8) }
                calls.incrementAndGet()
                tenants[query["subject"].orEmpty()] = query["tenant"].orEmpty()
                val (status, body) =
                    if (failing) {
                        500 to "{}"
                    } else {
                        200 to """{"allowed":${"${query["subject"]}|${query["resource"]}|${query["verb"]}" in allowed}}"""
                    }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    }
}

/** Grants from an external source (hub ADR 0016, spec/permissions.md section 2). */
@SpringBootTest(
    classes = [ExternalGrantsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.auto-provision=true",
        "eolent.identity.sign-in.principal-cache-duration=0s",
        "eolent.identity.external-grants.cache-duration=0s",
        "eolent.identity.external-grants.mapping[0].resource=users",
        "eolent.identity.external-grants.mapping[0].verb=view",
        "eolent.identity.external-grants.mapping[0].grants=Identity.Users.Read",
        "eolent.identity.external-grants.mapping[1].resource=operators",
        "eolent.identity.external-grants.mapping[1].verb=manage",
        "eolent.identity.external-grants.mapping[1].grants=Identity.HostOperators.Manage",
        "eolent.identity.external-grants.mapping[1].scope=host",
        "eolent.identity.external-grants.mapping[2].resource=resets",
        "eolent.identity.external-grants.mapping[2].verb=do",
        "eolent.identity.external-grants.mapping[2].grants=Identity.Users.ResetSignIn",
    ],
)
@AutoConfigureRestTestClient
class ExternalGrantsApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val modules: ModuleSet,
        private val access: AccessEvaluator,
    ) {
        private val mapper = JsonMapper.builder().build()

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, SqlVendor.of(dataSource))
            PermissionService.allowed.clear()
            PermissionService.tenants.clear()
            PermissionService.failing = false
        }

        private fun status(
            token: String,
            path: String,
        ): Int =
            client
                .get()
                .uri(path)
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
                .status
                .value()

        private fun asAdmin(
            method: String,
            path: String,
            body: Any? = null,
        ): Int {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(ADMIN)) }
            return (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                .exchange()
                .returnResult(String::class.java)
                .status
                .value()
        }

        private fun person(): String = "p-${UUID.randomUUID()}"

        @Test
        fun `what the permission service allows is what the person holds`() {
            val subject = person()
            val token = providerToken(subject, "$subject@alpha.example", verified = true)
            assertEquals(403, status(token, "/api/v1/users"))
            PermissionService.allowed += "$subject|users|view"
            assertEquals(200, status(token, "/api/v1/users"))
            PermissionService.allowed.clear()
            assertEquals(403, status(token, "/api/v1/users"), "taken away at the source: refused again")
        }

        @Test
        fun `a reset needs the permissions the person holds at the source too, and changes no role`() {
            val target = person()
            assertEquals(403, status(providerToken(target, "$target@alpha.example", verified = true), "/api/v1/users"))
            PermissionService.allowed += "$target|users|view"
            val users =
                mapper.readTree(
                    client
                        .get()
                        .uri("/api/v1/users?q=$target")
                        .headers { it.setBearerAuth(tokens.issue(ADMIN)) }
                        .exchange()
                        .returnResult(String::class.java)
                        .responseBody,
                )
            val id =
                users
                    .get("items")
                    .get(0)
                    .get("id")
                    .stringValue()
            val caller = person()
            val callerToken = providerToken(caller, "$caller@alpha.example", verified = true)
            PermissionService.allowed += "$caller|resets|do"

            fun reset(): Pair<Int, String?> {
                val result =
                    client
                        .post()
                        .uri("/api/v1/users/$id/actions/reset-sign-in")
                        .headers { it.setBearerAuth(callerToken) }
                        .exchange()
                        .returnResult(String::class.java)
                return result.status.value() to
                    result.responseBody?.takeIf { it.isNotEmpty() }?.let { mapper.readTree(it).get("code")?.stringValue() }
            }
            assertEquals(
                403 to "Eolent.PermissionNotHeld",
                reset(),
                "the target holds Identity.Users.Read at the source, the caller does not",
            )
            PermissionService.allowed += "$caller|users|view"
            // No roles are named, so the externally-managed refusal does not apply.
            assertEquals(200, reset().first)
        }

        @Test
        fun `a host operator's grants come from the service's host rows, asked with no tenant, and a disabled one holds nothing`() {
            val subject = person()
            val vendor = SqlVendor.of(dataSource)
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_host_operator (id, issuer, subject, status, created_at, updated_at, version) " +
                    "values (?, ?, ?, 'active', ?, ?, 'v1')",
                vendor.uuid(UUID.randomUUID()),
                PROVIDER,
                subject,
                now,
                now,
            )
            val token = providerToken(subject, tenant = null)
            assertEquals(403, status(token, "/api/v1/host/operators"))
            assertEquals("", PermissionService.tenants[subject], "a host row is asked with no tenant")
            PermissionService.allowed += "$subject|operators|manage"
            assertEquals(200, status(token, "/api/v1/host/operators"))
            jdbc.update("update eolent_identity_host_operator set status = 'disabled' where subject = ?", subject)
            assertEquals(401, status(token, "/api/v1/host/operators"), "a disabled operator does not sign in")
        }

        @Test
        fun `a permission service that cannot answer is a 503, never a pass`() {
            val subject = person()
            val token = providerToken(subject, "$subject@alpha.example", verified = true)
            PermissionService.allowed += "$subject|users|view"
            PermissionService.failing = true
            assertEquals(503, status(token, "/api/v1/users"))
        }

        @Test
        fun `case 10 - with the permission service down an active user still passes an Everyone check, and other checks are a 503`() {
            val subject = person()
            val token = providerToken(subject, "$subject@alpha.example", verified = true)
            PermissionService.allowed += "$subject|users|view"
            // The service is up: the access endpoint merges the Everyone permission with what the service allows.
            val body =
                client
                    .get()
                    .uri("/api/v1/me/access")
                    .headers { it.setBearerAuth(token) }
                    .exchange()
                    .returnResult(String::class.java)
                    .responseBody
            val view = mapper.readTree(body)
            assertEquals(listOf("Identity.People.Read", "Identity.Users.Read"), view.get("permissions").texts())
            val caller = Caller(PrincipalKind.USER, UUID.fromString(view.get("userId").stringValue()), TENANT)
            PermissionService.failing = true
            val asked = PermissionService.calls.get()
            assertTrue(access.holds(caller, TENANT, PEOPLE_READ), "answered locally while the service is down")
            assertEquals(asked, PermissionService.calls.get(), "an Everyone check does not call the service, and keeps no cache")
            assertEquals(503, status(token, "/api/v1/users"))
            assertEquals(503, status(token, "/api/v1/me/access"))
            val failure =
                assertFailsWith<PlatformException> {
                    access.holds(
                        caller,
                        TENANT,
                        com.eolentislabs.eolent.kernel.access
                            .PermissionName("Identity.Users.Read"),
                    )
                }
            assertEquals(503, failure.type.status)
        }

        // The denied attempts of the users list in tenant A, once the recording (in the background, then through the outbox)
        // has had the chance to arrive. It returns as soon as the count is `expected`; otherwise it reads for the whole
        // settle period, DENIED_WAIT_STEPS times DENIED_WAIT_MILLIS (5 s), so a count that is never reached waits it out.
        private fun deniedUserLists(expected: Int? = null): Int {
            val vendor = SqlVendor.of(dataSource)
            var count = 0
            repeat(DENIED_WAIT_STEPS) {
                dispatcher.dispatchDue()
                count =
                    jdbc.queryForObject(
                        "select count(*) from eolent_audit_entry " +
                            "where tenant_id = ? and outcome = 'denied' and operation = 'identityUsersList'",
                        Int::class.java,
                        vendor.uuid(TENANT),
                    )!!
                if (expected == null || count == expected) return count
                Thread.sleep(DENIED_WAIT_MILLIS)
            }
            return count
        }

        @Test
        fun `a refusal by the permission service is a denied attempt in the audit log, its outage is not`() {
            val subject = person()
            val token = providerToken(subject, "$subject@alpha.example", verified = true)
            val before = deniedUserLists()
            PermissionService.failing = true
            assertEquals(503, status(token, "/api/v1/users"))
            PermissionService.failing = false
            assertEquals(403, status(token, "/api/v1/users"))
            // Only the 403 is recorded: had the 503 been recorded too, the count would pass before + 1.
            assertEquals(before + 1, deniedUserLists(before + 1))
            // Given the time a late entry of the 503 would need too (the whole wait), the count is still one more.
            assertEquals(before + 1, deniedUserLists(before + 2), "the outage left no denied entry")
        }

        @Test
        fun `a check URI that names only the resource or only the verb is enough when the mapping varies only in it`() {
            fun problems(
                uri: String,
                vararg rows: Pair<String, String>,
            ) = ExternalGrantsConfiguration.problems(
                IdentityProperties.ExternalGrants(
                    checkUri = uri,
                    mapping =
                        rows.map { (resource, verb) ->
                            IdentityProperties.ExternalGrantMapping(resource, verb, listOf("Identity.Users.Read"))
                        },
                ),
                modules,
            )
            // Several resources, one verb: {verb} is not needed.
            assertEquals(
                emptyList(),
                problems("https://perm.example/check?subject={subject}&resource={resource}", "users" to "view", "roles" to "view"),
            )
            // One resource, several verbs: {resource} is not needed.
            assertEquals(
                emptyList(),
                problems(
                    "https://perm.example/check?subject={subject}&verb={verb}",
                    "users" to "view",
                    "users" to "list",
                ),
            )
            // The same URIs where the mapping varies in the other one: then the missing placeholder is reported.
            val noVerb = problems("https://perm.example/check?subject={subject}&resource={resource}", "users" to "view", "users" to "list")
            assertTrue(noVerb.single().contains("{verb}"), noVerb.toString())
            val noResource = problems("https://perm.example/check?subject={subject}&verb={verb}", "users" to "view", "roles" to "view")
            assertTrue(noResource.single().contains("{resource}"), noResource.toString())
        }

        @Test
        fun `the administrator stays the identity module's, and role changes answer 409`() {
            assertEquals(200, asAdmin("GET", "/api/v1/roles"), "reading roles keeps working")
            assertEquals(409, asAdmin("POST", "/api/v1/roles", mapOf("name" to "Clerk")))
            val admin = UUID.randomUUID()
            assertEquals(409, asAdmin("POST", "/api/v1/users", mapOf("email" to "x@alpha.example", "roleIds" to listOf(admin))))
            assertEquals(201, asAdmin("POST", "/api/v1/users", mapOf("email" to "y@alpha.example")), "an invitation without roles stays")
        }

        @Test
        fun `a mapping that names an unknown permission or the wrong scope is reported at startup`() {
            val problems =
                ExternalGrantsConfiguration.problems(
                    IdentityProperties.ExternalGrants(
                        checkUri = "https://perm.example/check?subject={subject}&resource={resource}&verb={verb}",
                        mapping =
                            listOf(
                                IdentityProperties.ExternalGrantMapping("users", "view", listOf("Nope.Nope.Read")),
                                IdentityProperties.ExternalGrantMapping("ops", "edit", listOf("Identity.Users.Read"), "host"),
                            ),
                    ),
                    modules,
                )
            assertEquals(2, problems.size, problems.toString())
            assertTrue(problems.any { "Nope.Nope.Read" in it })
        }

        @Test
        fun `a check URI that names neither the person nor the question is reported at startup`() {
            val problems =
                ExternalGrantsConfiguration.problems(
                    IdentityProperties.ExternalGrants(
                        checkUri = "https://perm.example/check",
                        mapping =
                            listOf(
                                IdentityProperties.ExternalGrantMapping("users", "view", listOf("Identity.Users.Read")),
                                IdentityProperties.ExternalGrantMapping("roles", "view", listOf("Identity.Users.Read")),
                            ),
                    ),
                    modules,
                )
            assertTrue(problems.any { "{subject}" in it }, problems.toString())
            assertTrue(problems.any { "{resource}" in it }, problems.toString())
        }

        @Test
        fun `a mapping without a check URI is reported at startup, not ignored`() {
            val problems =
                ExternalGrantsConfiguration.problems(
                    IdentityProperties.ExternalGrants(
                        mapping = listOf(IdentityProperties.ExternalGrantMapping("users", "view", listOf("Identity.Users.Read"))),
                    ),
                    modules,
                )
            assertTrue(problems.single().contains("check-uri is empty"), problems.toString())
        }

        @Test
        fun `a principal that is not a user is not asked about, so it keeps the identity module's grants`() {
            val vendor = SqlVendor.of(dataSource)
            val agent = UUID.randomUUID()
            val now = vendor.instant(Instant.now())
            jdbc.update(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, status, source, issuer, subject, " +
                    "created_at, updated_at, version) " +
                    "values (?, ?, 'agent', 'agent@alpha.example', 'active', 'seed', 'urn:test', 'agent', ?, ?, 'v1')",
                vendor.uuid(agent),
                vendor.uuid(TENANT),
                now,
                now,
            )
            assertNull(JdbcExternalSubjects(JdbcClient.create(dataSource), vendor).ofUser(TENANT, agent))
        }

        companion object {
            private const val DENIED_WAIT_STEPS = 50
            private const val DENIED_WAIT_MILLIS = 100L

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("eolent.identity.external-grants.check-uri") {
                    "http://127.0.0.1:${PermissionService.server.address.port}/check" +
                        "?subject={subject}&tenant={tenant}&resource={resource}&verb={verb}"
                }
            }
        }
    }
