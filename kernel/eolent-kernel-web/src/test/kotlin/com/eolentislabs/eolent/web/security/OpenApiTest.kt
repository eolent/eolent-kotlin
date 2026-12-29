package com.eolentislabs.eolent.web.security

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.servlet.client.RestTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The OpenAPI profile of hub spec/api-conventions.md, read from the description the secured test application serves. */
@SpringBootTest(
    classes = [SecuredApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.events.schema-base-uri=https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/",
    ],
)
@AutoConfigureRestTestClient
class OpenApiTest {
    @Autowired
    private lateinit var client: RestTestClient

    private val description: JsonNode by lazy {
        val result =
            client
                .get()
                .uri("/openapi/v1.json")
                .exchange()
                .returnResult(String::class.java)
        assertEquals(200, result.status.value())
        JsonMapper.builder().build().readTree(result.responseBody)
    }

    private fun operation(
        path: String,
        method: String,
    ): JsonNode = description.at("/paths/${path.replace("/", "~1")}/$method")

    private fun parameters(operation: JsonNode): List<String> =
        operation
            .get("parameters")
            ?.values()
            ?.map {
                it.get("name").stringValue()
            }.orEmpty()

    @Test
    fun `the description is OpenAPI 3_1 at openapi v1 json, with the bearer scheme and the Problem schema`() {
        assertTrue(description.get("openapi").stringValue().startsWith("3.1"), description.get("openapi").toString())
        assertEquals("bearer", description.at("/components/securitySchemes/bearerAuth/scheme").stringValue())
        assertEquals(
            setOf("type", "title", "status", "code", "traceId"),
            description
                .at("/components/schemas/Problem/required")
                .values()
                .map { it.stringValue() }
                .toSet(),
        )
    }

    @Test
    fun `an operation carries its id, its module's tag, its tenancy, permission and security`() {
        val list = operation("/api/v1/widgets", "get")
        assertEquals("widgetsWidgetsList", list.get("operationId").stringValue())
        assertEquals(listOf("widgets"), list.get("tags").values().map { it.stringValue() })
        assertEquals("tenantScoped", list.get("x-eolent-tenancy").stringValue())
        assertEquals("Widgets.Widgets.Read", list.get("x-eolent-permission").stringValue())
        assertTrue(list.at("/security/0").has("bearerAuth"))
        assertEquals("Widgets.Export", operation("/api/v1/widgets/export", "get").get("x-eolent-feature").stringValue())
        val status = operation("/api/v1/widgets-status", "get")
        assertEquals("none", status.get("x-eolent-tenancy").stringValue())
        assertEquals(0, status.get("security").size(), "a public operation needs no token")
    }

    @Test
    fun `a list declares its parameters and extensions, and the ListRequest object is not a parameter`() {
        val list = operation("/api/v1/widgets", "get")
        assertEquals(listOf("limit", "cursor", "sort", "includeTotal", "filter[name]"), parameters(list))
        assertEquals(listOf("name"), list.get("x-eolent-sortable").values().map { it.stringValue() })
        assertEquals(listOf("name"), list.get("x-eolent-filterable").values().map { it.stringValue() })
        assertFalse(list.get("x-eolent-searchable").booleanValue())
        assertEquals(200, list.at("/parameters/0/schema/maximum").intValue())
        assertEquals("#/components/schemas/Problem", list.at("/responses/400/content/application~1problem+json/schema/\$ref").stringValue())
    }

    @Test
    fun `an idempotent operation declares Idempotency-Key and its 422`() {
        val create = operation("/api/v1/widgets", "post")
        assertTrue("Idempotency-Key" in parameters(create))
        assertTrue(create.at("/responses").has("422"))
        assertNull(create.at("/responses").get("428"), "no If-Match is declared without ifMatch")
        assertTrue(create.at("/responses").has("503"), "a key still being processed is 503")
        // The problem statuses of the C# implementation: a tenant-scoped operation can miss its tenant (400), one that
        // needs a caller can lack it (401); without a path parameter nothing is 404.
        val me = operation("/api/v1/widgets-me", "get").at("/responses")
        assertTrue(me.has("400") && me.has("401") && me.has("403"), me.toString())
        assertNull(me.get("404"))
        val success = create.at("/responses").propertyNames().single { it.startsWith("2") }
        assertTrue(create.at("/responses/$success/content").has("application/json"), "the $success body of the create is application/json")
    }

    @Test
    fun `operation ids are unique`() {
        val ids =
            description.get("paths").values().flatMap { path ->
                path.properties().mapNotNull { (_, op) -> op.get("operationId")?.stringValue() }
            }
        assertEquals(ids.size, ids.toSet().size, ids.toString())
    }

    @Test
    fun `a Kotlin property that starts with is keeps its name in the description`() {
        val schema = description.at("/components/schemas/WidgetFlags")
        val names = setOf("isOpen", "isPublic", "done", "issue", "isMarked")
        assertEquals(names, schema.get("properties").propertyNames().toSet())
        assertEquals(
            setOf("isOpen", "isPublic", "done", "issue"),
            schema
                .get("required")
                .values()
                .map { it.stringValue() }
                .toSet(),
        )
        assertTrue(schema.get("properties").values().none { it.has("writeOnly") || it.has("readOnly") }, schema.toString())
    }
}
