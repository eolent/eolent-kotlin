package com.eolentislabs.eolent.identity.api

import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val BUILT_IN = "7c2e9b14-5a3d-4e68-9f01-2b8d6a4c7e35"
private const val BOSS = "boss@restart.example"

/** The database the two runs of [FormerIssuerRestartTest] share; no other test touches it. */
private object RestartDatabase : DatabaseOfItsOwn()

/**
 * An administrator is added to `eolent.identity.sign-in.former-issuer.administrators[n]` and the application is
 * restarted (hub ADR 0037, `spec/tokens.md` section 5b): two runs of the host on one database, one after the other.
 * The first refuses the administrator's token of the new issuer; the second, with the address listed, moves the same
 * user, who keeps the id and the roles.
 */
class FormerIssuerRestartTest {
    private val mapper = JsonMapper.builder().build()
    private val http = HttpClient.newHttpClient()

    private class Run(
        val context: ConfigurableApplicationContext,
        val port: Int,
    )

    private fun start(vararg settings: String): Run {
        val database = mutableMapOf<String, String>()
        RestartDatabase.register(DynamicPropertyRegistry { name, value -> database[name] = value.get().toString() })
        val arguments =
            (
                database.map { (name, value) -> "--$name=$value" } +
                    listOf(
                        "--server.port=0",
                        "--eolent.identity.seed=",
                        "--eolent.identity.host-seed=",
                        "--spring.autoconfigure.exclude=com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration",
                        "--eolent.tenancy.mode=single",
                        "--eolent.tenancy.built-in-tenant-id=$BUILT_IN",
                        "--eolent.tenancy.built-in-tenant-name=Acme",
                        "--eolent.identity.bootstrap.tenant-administrators[0]=$BOSS",
                        "--eolent.identity.sign-in.former-issuer.issuer=$OLD",
                        "--eolent.identity.sign-in.former-issuer.until=${Instant.now().plus(Duration.ofDays(30))}",
                    ) + settings
            ).toTypedArray()
        val context = SpringApplication(WithoutTenantsApplication::class.java).run(*arguments)
        return Run(context, checkNotNull(context.environment.getProperty("local.server.port")).toInt())
    }

    private fun get(
        run: Run,
        path: String,
        token: String,
    ): Pair<Int, JsonNode> {
        check(run.context.isActive)
        val request = HttpRequest.newBuilder(URI("http://localhost:${run.port}$path")).GET().header("Authorization", "Bearer $token")
        val answer = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return answer.statusCode() to mapper.readTree(answer.body().ifEmpty { "{}" })
    }

    /** The reasons the sign-in logs while [block] runs. */
    private fun reasonsOf(block: () -> Unit): List<String> {
        val written = CopyOnWriteArrayList<String>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    written += record.message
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
        return written.mapNotNull { Regex("reason=([a-z-]+)").find(it)?.groupValues?.get(1) }
    }

    private fun userOf(
        run: Run,
        token: String,
    ): JsonNode {
        val items = get(run, "/api/v1/users", token).second.get("items")
        return (0 until items.size()).map { items.get(it) }.single { it.get("email").stringValue() == BOSS }
    }

    @Test
    fun `an administrator listed after a restart moves with the same token, and keeps the id and the roles`() {
        val oldToken = providerToken("boss-old", BOSS, verified = true, tenant = null, issuer = OLD)
        val newToken = providerToken("boss-new", BOSS, verified = true, tenant = null, issuer = NEW)

        val before: JsonNode
        val first = start()
        try {
            assertEquals(200, get(first, "/api/v1/me/access", oldToken).first)
            before = userOf(first, oldToken)
            assertTrue(before.get("roleIds").size() > 0, "the administrator holds the administrator role")
            var status = 0
            val reasons = reasonsOf { status = get(first, "/api/v1/me/access", newToken).first }
            assertEquals(401, status)
            assertEquals(listOf("former-issuer-administrator-not-listed"), reasons)
        } finally {
            first.context.close()
        }

        val second = start("--eolent.identity.sign-in.former-issuer.administrators[0]=${BOSS.uppercase()}")
        try {
            assertEquals(200, get(second, "/api/v1/me/access", newToken).first)
            val after = userOf(second, newToken)
            assertEquals(before.get("id").stringValue(), after.get("id").stringValue(), "the same user")
            assertEquals(before.get("roleIds").toString(), after.get("roleIds").toString(), "the same roles")
            assertEquals(401, get(second, "/api/v1/me/access", oldToken).first, "the former issuer's token is the old pair")
        } finally {
            second.context.close()
        }
    }
}
