package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Health, the localization resources and the application's own tokens, on the secured test application. */
@SpringBootTest(
    classes = [SecuredApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
    ],
)
@AutoConfigureRestTestClient
class PlatformTest {
    @Autowired
    private lateinit var client: RestTestClient

    @Autowired
    private lateinit var tokens: OwnTokenIssuer

    private val mapper = JsonMapper.builder().build()

    private fun get(
        path: String,
        vararg headers: Pair<String, String>,
    ) = client
        .get()
        .uri(path)
        .headers { h -> headers.forEach { (n, v) -> h.add(n, v) } }
        .exchange()
        .returnResult(String::class.java)

    @Test
    fun `health answers without a token and is not cached`() {
        val live = get("/health/live")
        assertEquals(200, live.status.value())
        assertEquals("no-store", live.responseHeaders.cacheControl)
        val ready = get("/health/ready")
        assertEquals(200, ready.status.value())
        assertEquals("ready", mapper.readTree(ready.responseBody).get("status").stringValue())
    }

    @Test
    fun `the resources operation serves a culture with its fallback, publicly, and caches by entity tag`() {
        val czech = get("/api/v1/localization/resources/cs-CZ")
        assertEquals(200, czech.status.value())
        val body = mapper.readTree(czech.responseBody)
        assertEquals("cs", body.get("culture").stringValue())
        assertEquals("cs", czech.responseHeaders.getFirst("Content-Language"))
        assertEquals("public, max-age=300", czech.responseHeaders.cacheControl)
        assertEquals("Nenalezeno", body.at("/messages/Eolent.NotFound.Title").stringValue())
        val etag = czech.responseHeaders.eTag!!
        assertEquals(304, get("/api/v1/localization/resources/cs-CZ", "If-None-Match" to etag).status.value())
        assertEquals("en", mapper.readTree(get("/api/v1/localization/resources/de").responseBody).get("culture").stringValue())
        val invalid = get("/api/v1/localization/resources/not_a_culture")
        assertEquals(400, invalid.status.value())
        assertEquals("culture", mapper.readTree(invalid.responseBody).at("/errors/0/parameter").stringValue())
    }

    @Test
    fun `the application's own tokens are accepted by its own checks`() {
        val tenant = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
        val user = Caller(PrincipalKind.USER, UUID.fromString("2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40"), tenant)
        val answer =
            client
                .get()
                .uri("/api/v1/widgets")
                .headers { it.setBearerAuth(tokens.issue(user)) }
                .exchange()
                .returnResult(String::class.java)
        assertEquals(200, answer.status.value())
        assertTrue(user.id.toString() in answer.responseBody!!)
    }
}
