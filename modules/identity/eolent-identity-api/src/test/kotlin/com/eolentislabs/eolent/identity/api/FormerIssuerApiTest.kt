package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.tenants.application.AdministratorRequest
import com.eolentislabs.eolent.tenants.application.CreateTenant
import com.eolentislabs.eolent.tenants.application.TenantService
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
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
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A clock the tests move forward to pass the end date of the rule; it is put back after each test. */
class OffsetClock : Clock() {
    @Volatile
    var offset: Duration = Duration.ZERO

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = Instant.now().plus(offset)
}

@TestConfiguration(proxyBeanMethods = false)
class OffsetClockConfiguration {
    @Bean
    fun offsetClock(): OffsetClock = OffsetClock()
}

/** The end date of the rule in the tests: 60 days ahead of the start of the run. */
private val UNTIL: Instant = Instant.now().plus(Duration.ofDays(60)).let { Instant.ofEpochSecond(it.epochSecond) }

internal const val OLD = PROVIDER
internal const val NEW = "https://new-idp.example"
private const val THIRD = "https://third-idp.example"

private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

/**
 * The former-issuer rule at sign-in (hub ADR 0037, `spec/tokens.md` section 5b), on a real database: a deployment that
 * moved from [OLD] to [NEW] with the rule on until 60 days ahead and one administrator listed.
 */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.identity.sign-in.former-issuer.issuer=$OLD",
        "eolent.identity.sign-in.former-issuer.administrators[0]= Boss@Alpha.Example ",
        "eolent.identity.sign-in.group-roles.tenant-roles[admins]=@administrator",
        // Every token is checked against the database, so the tests see each step.
        "eolent.identity.sign-in.principal-cache-duration=0s",
    ],
)
@Import(OffsetClockConfiguration::class)
@AutoConfigureRestTestClient
class FormerIssuerApiTest
    @Autowired
    constructor(
        private val client: RestTestClient,
        private val tokens: OwnTokenIssuer,
        private val jdbc: JdbcTemplate,
        private val dispatcher: OutboxDispatcher,
        private val dataSource: DataSource,
        private val clock: OffsetClock,
        private val tenants: TenantService,
    ) {
        private val mapper = JsonMapper.builder().build()
        private val vendor by lazy { SqlVendor.of(dataSource) }

        @BeforeEach
        fun clear() {
            dispatcher.dispatchDue()
            IdentityTestData.clear(jdbc, vendor)
            jdbc.update("update eolent_identity_principal set group_roles = null, groups_issued_at = null")
            jdbc.update("delete from eolent_outbox where type like 'identity.user.%'")
        }

        @AfterEach
        fun putClockBack() {
            clock.offset = Duration.ZERO
        }

        private fun accessAnswer(token: String): Pair<Int, String?> =
            client
                .get()
                .uri("/api/v1/me/access")
                .headers { it.setBearerAuth(token) }
                .exchange()
                .returnResult(String::class.java)
                // The trace id is the request's own.
                .let { it.status.value() to it.responseBody?.replace(Regex("\"traceId\":\"[0-9a-f]+\""), "") }

        /** The lines the sign-in writes while [block] runs (System.Logger of the JDK writes to java.util.logging here). */
        private fun linesOf(block: () -> Unit): List<String> {
            val written = CopyOnWriteArrayList<String>()
            val handler =
                object : Handler() {
                    override fun publish(record: LogRecord) {
                        written += "${record.level}: ${record.message}"
                    }

                    override fun flush() = Unit

                    override fun close() = Unit
                }
            val logger = Logger.getLogger("com.eolentislabs.eolent.identity.application.SignInResolver")
            val before = logger.level
            logger.level = Level.INFO
            logger.addHandler(handler)
            try {
                block()
            } finally {
                logger.removeHandler(handler)
                logger.level = before
            }
            return written
        }

        private fun refusedWith(
            reason: String,
            user: String? = null,
            issuer: String = NEW,
            attempt: () -> Int,
        ) {
            var status = 0
            val lines = linesOf { status = attempt() }
            assertEquals(401, status, reason)
            assertEquals(
                listOf("INFO: Sign-in refused: reason=$reason issuer=$issuer tenant=$TENANT user=${user ?: "-"}"),
                lines,
                reason,
            )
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
        ): Pair<Int, JsonNode?> {
            val spec = client.method(HttpMethod.valueOf(method)).uri(path).headers { it.setBearerAuth(tokens.issue(ADMIN)) }
            val result =
                (if (body != null) spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)) else spec)
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to result.responseBody?.takeIf { it.isNotEmpty() }?.let(mapper::readTree)
        }

        private fun user(id: String): JsonNode = call("GET", "/api/v1/users/$id").second!!

        private fun administratorRole(): String =
            call(
                "GET",
                "/api/v1/roles",
            ).second!!.get("items").items().first { it.get("isAdministrator").booleanValue() }.get("id").stringValue()

        private fun role(name: String): String = call("POST", "/api/v1/roles", mapOf("name" to name)).second!!.get("id").stringValue()

        private fun assign(
            id: String,
            roleId: String,
        ) = assertEquals(200, call("PUT", "/api/v1/users/$id/roles/$roleId").first)

        /** An invited user who signed in at [issuer] with the verified [email]: active, bound there. */
        private fun bound(
            email: String,
            issuer: String = OLD,
            subject: String = "sub-${UUID.randomUUID()}",
            role: String? = null,
        ): Pair<String, String> {
            val id = call("POST", "/api/v1/users", mapOf("email" to email)).second!!.get("id").stringValue()
            role?.let { assign(id, it) }
            assertEquals(200, access(providerToken(subject, email, verified = true, issuer = issuer)))
            return id to subject
        }

        private fun binding(id: String): Pair<String?, String?> =
            jdbc
                .queryForMap("select issuer, subject from eolent_identity_principal where id = ?", vendor.uuid(UUID.fromString(id)))
                .let { it["issuer"] as String? to it["subject"] as String? }

        private fun events(
            type: String,
            id: String,
        ): Int = jdbc.queryForObject("select count(*) from eolent_outbox where type = ? and json like ?", Int::class.java, type, "%$id%")!!

        private fun auditEntries(id: String): List<JsonNode> {
            dispatcher.dispatchDue()
            return call("GET", "/api/v1/audit-logs?filter[resource.id]=$id&sort=occurredAt").second!!.get("items").items()
        }

        private fun move(
            subject: String,
            email: String,
            verified: Boolean = true,
            issuer: String = NEW,
            extra: Map<String, Any> = emptyMap(),
        ): Int = access(providerToken(subject, email, verified = verified, issuer = issuer, extra = extra, lifetimeSeconds = 30))

        @Test
        fun `a person of the former issuer moves at the first sign-in - the same id, roles and name, one audit entry, one event`() {
            val clerk = role("Clerk")
            val (id, oldSubject) = bound("ann@alpha.example", role = clerk)
            assertTrue(user(id).get("awaitingMove").booleanValue(), "bound to the former issuer")
            val entriesBefore = auditEntries(id).size
            val subject = "ann-new-${UUID.randomUUID()}"

            assertEquals(200, move(subject, "ann@alpha.example"))

            val ann = user(id)
            assertEquals("active", ann.get("status").stringValue())
            assertEquals(listOf(clerk), ann.get("roleIds").items().map { it.stringValue() })
            assertFalse(ann.get("awaitingMove").booleanValue())
            assertEquals(NEW to subject, binding(id))
            assertEquals(1, events("identity.user.moved", id))
            val entries = auditEntries(id)
            assertEquals(entriesBefore + 1, entries.size)
            val last = entries.last().toString()
            // The entry says where the person was and where they went.
            listOf(OLD, oldSubject, NEW, subject).forEach { assertTrue(it in last, "$it is in $last") }
            // The new token is the user now; the old issuer's token is not (the user is bound to the new pair).
            assertEquals(200, access(providerToken(subject, issuer = NEW)))
            assertEquals(401, access(providerToken(oldSubject, "ann@alpha.example", verified = true, issuer = OLD)))
        }

        @Test
        fun `the address in other letter case or with spaces moves, a former issuer that differs by a trailing slash does not`() {
            val (id, _) = bound("bob@alpha.example")
            assertEquals(200, move("bob-new", " BOB@Alpha.Example "))
            assertEquals(NEW, binding(id).first)

            val (slash, _) = bound("cy@alpha.example", issuer = "$OLD/")
            assertEquals(401, move("cy-new", "cy@alpha.example"))
            assertEquals("$OLD/", binding(slash).first)
            assertEquals(0, events("identity.user.moved", slash))
        }

        @Test
        fun `each condition broken alone refuses the sign-in and writes nothing`() {
            // 2: an address the issuer did not verify, and an address that is not the user's.
            val (unverified, _) = bound("dan@alpha.example")
            assertEquals(401, move("dan-new", "dan@alpha.example", verified = false))
            assertEquals(401, move("dan-other", "dan2@alpha.example"))
            // 3: bound to a third issuer, disabled.
            val (third, _) = bound("eva@alpha.example", issuer = THIRD)
            assertEquals(401, move("eva-new", "eva@alpha.example"))
            val (disabled, _) = bound("fred@alpha.example")
            assertEquals(200, call("POST", "/api/v1/users/$disabled/actions/disable").first)
            assertEquals(401, move("fred-new", "fred@alpha.example"))
            // 5: an administrator whose address is not listed.
            val (admin, _) = bound("gina@alpha.example", role = administratorRole())
            assertEquals(401, move("gina-new", "gina@alpha.example"))
            // 4: after the end date.
            val (late, _) = bound("hal@alpha.example")
            clock.offset = Duration.between(Instant.now(), UNTIL).plusSeconds(1)
            assertEquals(401, move("hal-new", "hal@alpha.example"))
            clock.offset = Duration.ZERO

            listOf(unverified, third, disabled, admin, late).forEach {
                assertEquals(0, events("identity.user.moved", it))
                assertEquals(OLD != binding(it).first, it == third, "$it stays bound where it was")
            }
            assertEquals("disabled", user(disabled).get("status").stringValue())
            assertEquals(THIRD, binding(third).first)
        }

        @Test
        fun `every refusal says why in the log - one line with the reason, the issuer, the tenant and the user - and answers alike`() {
            // No invitation and no auto-provisioning; an address the issuer did not verify.
            refusedWith("no-user") { move("zed-new", "zed@alpha.example") }
            val (unverified, _) = bound("una@alpha.example")
            refusedWith("address-not-verified") { move("una-new", "una@alpha.example", verified = false) }
            // The rule is on, and a condition of it fails.
            val (third, _) = bound("eva@alpha.example", issuer = THIRD)
            refusedWith("former-issuer-not-bound", third) { move("eva-new", "eva@alpha.example") }
            val (admin, _) = bound("gina@alpha.example", role = administratorRole())
            refusedWith("former-issuer-administrator-not-listed", admin) { move("gina-new", "gina@alpha.example") }
            val (inactive, _) = bound("fred@alpha.example")
            assertEquals(200, call("POST", "/api/v1/users/$inactive/actions/disable").first)
            refusedWith("former-issuer-user-not-active", inactive) { move("fred-new", "fred@alpha.example") }
            // A second account of the issuer with an address that is bound; the user bound to the pair that is disabled.
            val (owner, _) = bound("ida@alpha.example", issuer = NEW, subject = "ida-first")
            refusedWith("address-taken", owner) { move("ida-second", "ida@alpha.example") }
            val (gone, goneSubject) = bound("kay@alpha.example", issuer = NEW)
            assertEquals(200, call("POST", "/api/v1/users/$gone/actions/disable").first)
            refusedWith("user-disabled", gone) { move(goneSubject, "kay@alpha.example") }
            // No user could be bound to a subject longer than the column.
            refusedWith("subject-unusable") { move("s".repeat(201), "long@alpha.example") }
            // After the end date: the former issuer's user stays, and a third issuer's user is just bound elsewhere.
            val (late, _) = bound("hal@alpha.example")
            val (elsewhere, _) = bound("ivy@alpha.example", issuer = THIRD)
            clock.offset = Duration.between(Instant.now(), UNTIL).plusSeconds(1)
            refusedWith("former-issuer-until-passed", late) { move("hal-new", "hal@alpha.example") }
            refusedWith("other-issuer", elsewhere) { move("ivy-new", "ivy@alpha.example") }
            clock.offset = Duration.ZERO

            // The caller learns nothing: the answers of two different reasons are the same.
            val a = accessAnswer(providerToken("zed-new", "zed@alpha.example", verified = true, issuer = NEW, lifetimeSeconds = 30))
            val b = accessAnswer(providerToken("eva-new", "eva@alpha.example", verified = true, issuer = NEW, lifetimeSeconds = 30))
            assertEquals(a, b)
            assertEquals(401, a.first)
            // Nothing personal is in a line, and a person who is let in writes none.
            val ok = bound("ola@alpha.example").first
            assertEquals(emptyList(), linesOf { assertEquals(200, move("ola-new", "ola@alpha.example")) })
            assertEquals(NEW, binding(ok).first)
            assertEquals(OLD, binding(unverified).first)
        }

        @Test
        fun `1 - a pair that is bound already signs in as its own user, and nobody else moves to it`() {
            val (owner, _) = bound("ida@alpha.example", issuer = NEW, subject = "shared")
            val (waiting, _) = bound("jan@alpha.example")
            assertEquals(200, move("shared", "jan@alpha.example"), "the pair is the owner's")
            assertEquals(OLD, binding(waiting).first)
            assertEquals(0, events("identity.user.moved", waiting))
            assertEquals(NEW, binding(owner).first)
        }

        @Test
        fun `a disabled user enabled before the end date moves, after it only the reset lets them in`() {
            val (early, _) = bound("kim@alpha.example")
            val (late, _) = bound("lee@alpha.example")
            assertEquals(200, call("POST", "/api/v1/users/$early/actions/disable").first)
            assertEquals(200, call("POST", "/api/v1/users/$late/actions/disable").first)
            assertEquals(401, move("kim-new", "kim@alpha.example"))
            assertEquals(200, call("POST", "/api/v1/users/$early/actions/enable").first)
            assertEquals(200, move("kim-new", "kim@alpha.example"))
            assertEquals(NEW, binding(early).first)

            clock.offset = Duration.between(Instant.now(), UNTIL).plusSeconds(1)
            assertEquals(200, call("POST", "/api/v1/users/$late/actions/enable").first)
            assertEquals(401, move("lee-new", "lee@alpha.example"), "the rule is off")
            // The reset: the person is invited again with the verified address and accepts it.
            assertEquals(200, call("POST", "/api/v1/users/$late/actions/reset-sign-in").first)
            assertEquals(200, move("lee-new", "lee@alpha.example"))
            assertEquals("active", user(late).get("status").stringValue())
            assertEquals(NEW, binding(late).first)
        }

        @Test
        fun `two first requests at once make one move, and both are answered as the same person`() {
            val (id, _) = bound("max@alpha.example")
            val token = providerToken("max-new", "max@alpha.example", verified = true, issuer = NEW)
            val statuses =
                Executors.newFixedThreadPool(PARALLEL).use { pool ->
                    pool.invokeAll((1..PARALLEL).map { Callable { access(token) } }).map { it.get() }
                }
            assertEquals(List(PARALLEL) { 200 }, statuses)
            assertEquals(1, events("identity.user.moved", id))
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from eolent_identity_principal where issuer = ? and subject = 'max-new'",
                    Int::class.java,
                    NEW,
                ),
            )
            assertEquals(NEW to "max-new", binding(id))
        }

        @Test
        fun `the same address in two tenants - only the user of the token's tenant moves`() {
            val (alpha, _) = bound("nia@alpha.example")
            val other =
                tenants.create(
                    CreateTenant("former-${UUID.randomUUID().toString().take(8)}", "Other", AdministratorRequest("root@other.example")),
                )
            dispatcher.dispatchDue()
            val now = vendor.instant(Instant.now())
            val otherId = UUID.randomUUID()
            jdbc.update(
                "insert into eolent_identity_principal (id, tenant_id, kind, email, status, source, issuer, subject, " +
                    "created_at, updated_at, version) " +
                    "values (?, ?, 'user', 'nia@alpha.example', 'active', 'invited', ?, 'nia-old', ?, ?, 'v1')",
                vendor.uuid(otherId),
                vendor.uuid(other.id),
                OLD,
                now,
                now,
            )
            assertEquals(200, move("nia-new", "nia@alpha.example"))
            assertEquals(NEW, binding(alpha).first)
            assertEquals(OLD, binding(otherId.toString()).first)
            jdbc.update("delete from eolent_identity_principal where id = ?", vendor.uuid(otherId))
        }

        @Test
        fun `an invitation is accepted as before while the rule is on`() {
            val id = call("POST", "/api/v1/users", mapOf("email" to "oli@alpha.example")).second!!.get("id").stringValue()
            assertEquals(200, move("oli-new", "oli@alpha.example"))
            assertEquals("active", user(id).get("status").stringValue())
            assertEquals(NEW to "oli-new", binding(id))
            assertEquals(0, events("identity.user.moved", id))
            assertEquals(1, events("identity.user.activated", id))
        }

        @Test
        fun `an administrator only through a group, not listed, is refused and keeps the role and a listed one moves and then loses it`() {
            val groups = mapOf<String, Any>("groups" to listOf("admins"))
            val none = mapOf<String, Any>("groups" to emptyList<String>())
            val administrator = administratorRole()

            // Not listed: bound through a token of the former issuer that gives the role from the group.
            invite("pat@alpha.example")
            assertEquals(200, oldToken("pat-old", "pat@alpha.example", groups))
            val pat = idOf("pat@alpha.example")
            assertEquals(listOf(administrator), roleIds(pat))
            Thread.sleep(SECOND)
            assertEquals(401, move("pat-new", "pat@alpha.example", extra = none))
            assertEquals(listOf(administrator), roleIds(pat), "a person who is refused is not reconciled")
            assertEquals(OLD, binding(pat).first)

            // Listed (the address is in other letter case and with spaces in the setting): moved, then reconciled.
            invite("boss@alpha.example")
            assertEquals(200, oldToken("boss-old", "boss@alpha.example", groups))
            val boss = idOf("boss@alpha.example")
            assertEquals(listOf(administrator), roleIds(boss))
            Thread.sleep(SECOND)
            assertEquals(200, move("boss-new", "boss@alpha.example", extra = none))
            assertEquals(NEW to "boss-new", binding(boss))
            assertEquals(emptyList(), roleIds(boss), "the same token took the role away")
        }

        private fun oldToken(
            subject: String,
            email: String,
            groups: Map<String, Any>,
        ): Int = access(providerToken(subject, email, verified = true, issuer = OLD, extra = groups, lifetimeSeconds = 30))

        private fun invite(email: String) = assertEquals(201, call("POST", "/api/v1/users", mapOf("email" to email)).first)

        private fun idOf(email: String): String =
            call("GET", "/api/v1/users?q=$email")
                .second!!
                .get("items")
                .items()
                .single()
                .get("id")
                .stringValue()

        private fun roleIds(id: String): List<String> = user(id).get("roleIds").items().map { it.stringValue() }

        @Test
        fun `awaitingMove is shown and filtered while the rule is on, and is false for everybody after the end date`() {
            val (waiting, _) = bound("quin@alpha.example")
            val (moved, _) = bound("rae@alpha.example")
            assertEquals(200, move("rae-new", "rae@alpha.example"))

            fun listed(value: String): Set<String> =
                call(
                    "GET",
                    "/api/v1/users?filter[awaitingMove]=$value&limit=100",
                ).second!!.get("items").items().map { it.get("id").stringValue() }.toSet()
            assertTrue(waiting in listed("true"))
            assertFalse(moved in listed("true"))
            assertTrue(moved in listed("false"))
            assertFalse(waiting in listed("false"))
            assertEquals(400, call("GET", "/api/v1/users?filter[awaitingMove]=maybe").first)

            clock.offset = Duration.between(Instant.now(), UNTIL).plusSeconds(1)
            assertEquals(emptySet(), listed("true"))
            assertFalse(user(waiting).get("awaitingMove").booleanValue())
        }

        @Test
        fun `a reset person is let in by a token of the old issuer only with the verified address the reset left`() {
            val (id, oldSubject) = bound("sam@alpha.example")
            assertEquals(200, call("POST", "/api/v1/users/$id/actions/reset-sign-in").first)
            assertEquals("invited", user(id).get("status").stringValue())
            // Not moved back by the rule: the user is invited, so it accepts an invitation like anybody.
            assertEquals(401, access(providerToken(oldSubject, issuer = OLD)), "no verified address")
            assertEquals(200, access(providerToken(oldSubject, "sam@alpha.example", verified = true, issuer = OLD)))
            assertEquals(OLD to oldSubject, binding(id))
        }

        companion object {
            private const val PARALLEL = 16
            private const val SECOND = 1100L

            @JvmStatic
            @DynamicPropertySource
            fun properties(registry: DynamicPropertyRegistry) {
                TestDatabase.register(registry)
                registry.add("eolent.identity.sign-in.former-issuer.until") { UNTIL.toString() }
            }
        }
    }
