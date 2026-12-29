package com.eolentislabs.eolent.web.security

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** List requests and Idempotency-Key against the secured test application (hub spec/api-conventions.md sections 5 and 7). */
@SpringBootTest(
    classes = [SecuredApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
    ],
)
@AutoConfigureRestTestClient
class ApiConventionsTest {
    @Autowired
    private lateinit var client: RestTestClient

    private val mapper = JsonMapper.builder().build()

    private val user: String =
        SignedJWT(
            JWSHeader(JWSAlgorithm.HS256),
            JWTClaimsSet
                .Builder()
                .subject("2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40")
                .claim("tenant_id", "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
                .expirationTime(Date(System.currentTimeMillis() + 300_000))
                .build(),
        ).apply { sign(MACSigner("a test key of at least thirty-two bytes for HS256".toByteArray())) }.serialize()

    private fun get(path: String): Pair<Int, JsonNode> {
        val result =
            client
                .get()
                .uri(path)
                .headers { it.setBearerAuth(user) }
                .exchange()
                .returnResult(String::class.java)
        return result.status.value() to mapper.readTree(result.responseBody ?: "{}")
    }

    private fun create(
        key: String?,
        body: String,
    ) = client
        .post()
        .uri("/api/v1/widgets")
        .headers { h ->
            h.setBearerAuth(user)
            key?.let { h.add("Idempotency-Key", it) }
        }.contentType(MediaType.APPLICATION_JSON)
        .body(body)
        .exchange()
        .returnResult(String::class.java)

    @Test
    fun `a list pages with an opaque cursor and gives the total only when asked`() {
        val (status, first) = get("/api/v1/widgets?limit=2&includeTotal=true")
        assertEquals(200, status)
        assertEquals(listOf("widget 1", "widget 2"), first.get("items").values().map { it.stringValue() })
        assertEquals(5, first.get("totalCount").intValue())
        val cursor = first.get("nextCursor").stringValue()
        val (_, second) = get("/api/v1/widgets?limit=2&cursor=$cursor")
        assertEquals(listOf("widget 3", "widget 4"), second.get("items").values().map { it.stringValue() })
        assertNull(second.get("totalCount").takeUnless { it.isNull })
        val (_, last) = get("/api/v1/widgets?limit=2&cursor=${second.get("nextCursor").stringValue()}")
        assertEquals(listOf("widget 5"), last.get("items").values().map { it.stringValue() })
        assertEquals(true, last.get("nextCursor").isNull)
    }

    @Test
    fun `a Kotlin property that starts with is keeps its name in a request and its answer`() {
        val sent = """{ "isOpen": true, "isPublic": true, "done": null, "issue": "none", "isMarked": true }"""
        val result =
            client
                .post()
                .uri("/api/v1/widgets-flags")
                .contentType(MediaType.APPLICATION_JSON)
                .body(sent)
                .exchange()
                .returnResult(String::class.java)
        assertEquals(200, result.status.value(), result.responseBody)
        assertEquals(mapper.readTree(sent), mapper.readTree(result.responseBody))
    }

    @Test
    fun `a bad list parameter or a cursor of another order is a validation error that names it`() {
        val (status, body) = get("/api/v1/widgets?sort=secret&filter[owner]=x")
        assertEquals(400, status)
        assertEquals(listOf("sort", "filter[owner]"), body.get("errors").values().map { it.get("parameter").stringValue() })
        val cursor = get("/api/v1/widgets?limit=1").second.get("nextCursor").stringValue()
        val (twice, repeated) = get("/api/v1/widgets?limit=1&cursor=$cursor&cursor=$cursor")
        assertEquals(400, twice)
        assertEquals("cursor", repeated.at("/errors/0/parameter").stringValue())
        val (reordered, problem) = get("/api/v1/widgets?limit=1&sort=-name&cursor=$cursor")
        assertEquals(400, reordered)
        assertEquals("cursor", problem.at("/errors/0/parameter").stringValue())
    }

    @Test
    fun `a repeated request with the same key gets the original response, and another body is 422`() {
        val key = UUID.randomUUID().toString()
        val first = create(key, """{ "name": "blue" }""")
        assertEquals(201, first.status.value())
        val again = create(key, """{ "name": "blue" }""")
        assertEquals(201, again.status.value())
        assertEquals(first.responseBody, again.responseBody)
        assertEquals(first.responseHeaders.getFirst("Location"), again.responseHeaders.getFirst("Location"))
        val other = create(key, """{ "name": "red" }""")
        assertEquals(422, other.status.value())
        assertEquals("Eolent.IdempotencyKeyReuse", mapper.readTree(other.responseBody).get("code").stringValue())
        // Without a key every request runs, and an empty key is refused rather than ignored.
        val number = mapper.readTree(create(null, "{}").responseBody).get("number").intValue()
        assertEquals(number + 1, mapper.readTree(create(null, "{}").responseBody).get("number").intValue())
        assertEquals(400, create("", "{}").status.value())
    }

    @Autowired
    private lateinit var store: MemoryIdempotencyStore

    @Test
    fun `a success whose response cannot be stored is still answered as a success`() {
        store.failNextComplete = true
        val answer = create(UUID.randomUUID().toString(), """{ "name": "kept" }""")
        assertEquals(201, answer.status.value())
        assertEquals("kept", mapper.readTree(answer.responseBody).get("name").stringValue())
    }

    @Test
    fun `a request that loses the race for its key is answered from the winner, not with a failure`() {
        val lost = create(UUID.randomUUID().toString(), """{ "race": true }""")
        assertEquals(201, lost.status.value())
        assertEquals("""{"winner":true}""", lost.responseBody)
        assertEquals("/api/v1/widgets/winner", lost.responseHeaders.getFirst("Location"))
        assertNull(lost.responseHeaders.getFirst("ETag"), "the losing handler's ETag does not survive the replay")
    }

    @Test
    fun `a claim refused by the store is answered from the winner, and the handler does not run`() {
        store.winnerOfNextClaim =
            com.eolentislabs.eolent.kernel.idempotency
                .IdempotencyResponse(201, "application/json", "/api/v1/widgets/first", null, "{\"first\":true}".toByteArray())
        val lost = create(UUID.randomUUID().toString(), """{ "name": "second" }""")
        assertEquals(201, lost.status.value())
        assertEquals("""{"first":true}""", lost.responseBody)
        assertEquals("/api/v1/widgets/first", lost.responseHeaders.getFirst("Location"))
    }
}
