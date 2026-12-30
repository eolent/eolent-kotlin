package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(ShopController::class, TeapotAdvice::class)
open class TestApplication {
    /** A filter that fails, so the servlet container answers with its error page. */
    @org.springframework.context.annotation.Bean
    open fun failingFilter(): org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter> =
        org.springframework.boot.web.servlet.FilterRegistrationBean<jakarta.servlet.Filter>(
            jakarta.servlet.Filter { request, response, chain ->
                if ((request as jakarta.servlet.http.HttpServletRequest).requestURI == "/api/v1/filter-fails") error("filter failed")
                chain.doFilter(request, response)
            },
        )
}

/** Writing it as JSON fails: its one property throws. */
class Unwritable {
    val value: String get() = error("cannot be read")
}

/** Formatting it in a message fails. */
class Unprintable {
    override fun toString(): String = error("cannot be printed")
}

/** An exception the application maps itself, with its own @ExceptionHandler. */
class TeapotException : RuntimeException()

/** An exception class that declares its status. */
@org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CONFLICT)
class DeclaredConflict : RuntimeException("declared")

@org.springframework.web.bind.annotation.RestControllerAdvice
class TeapotAdvice {
    @org.springframework.web.bind.annotation.ExceptionHandler(TeapotException::class)
    fun teapot(): org.springframework.http.ResponseEntity<String> =
        org.springframework.http.ResponseEntity
            .status(418)
            .body("teapot")
}

@RestController
class ShopController(
    private val modules: ModuleSet,
) {
    @GetMapping("/api/v1/orders/{id}")
    fun order(
        @PathVariable id: String,
    ): Map<String, String> =
        when (id) {
            "closed" -> throw ModuleException(modules.errors.type(ErrorCode("Shop.Orders.Closed")), "closed", mapOf("number" to "A-1"))

            "unwritable" -> throw ModuleException(
                modules.errors.type(ErrorCode("Shop.Orders.Closed")),
                "closed",
                mapOf("number" to "A-2", "order" to Unwritable()),
            )

            "missing" -> throw NotFoundException()

            "teapot" -> throw TeapotException()

            "declared" -> throw DeclaredConflict()

            "boom" -> error("SELECT * FROM secret_table failed at /srv/app/Repository.kt:42")

            else -> mapOf("id" to id)
        }

    @PostMapping("/api/v1/orders")
    fun create(
        @RequestBody body: Map<String, Any?>,
    ): Map<String, Any?> = body

    @GetMapping("/api/v1/count")
    fun count(
        @RequestParam n: Int,
    ): Int = n

    @GetMapping("/api/v1/duplicate")
    fun duplicate(): Nothing {
        fun item(
            field: String,
            arguments: Map<String, Any?>,
        ) = ValidationItem(ErrorCode("Shop.Orders.Duplicate"), ProblemLocation.Pointer("/$field"), arguments = arguments)
        throw ValidationException(
            listOf(
                item("given", mapOf("existingId" to java.util.UUID.fromString("0190b7a0-0000-7000-8000-000000000001"))),
                item("missing", emptyMap()),
                item("absent", mapOf("existingId" to null)),
                item("failing", mapOf("existingId" to Unprintable())),
            ),
        )
    }

    @GetMapping("/api/v1/invalid")
    fun invalid(): Nothing =
        throw ValidationException(
            listOf(
                ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/email")),
                ValidationItem(PlatformErrors.Items.UNKNOWN_VALUE, ProblemLocation.Parameter("sort")),
            ),
        )
}

@SpringBootTest(classes = [TestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class ProblemDetailsTest {
    @Autowired
    private lateinit var client: RestTestClient

    private val mapper = JsonMapper.builder().build()

    private class Response(
        val status: Int,
        val headers: org.springframework.http.HttpHeaders,
        val body: JsonNode,
    )

    private fun get(
        path: String,
        vararg headers: Pair<String, String>,
    ): Response {
        val result =
            client
                .get()
                .uri(path)
                .headers { h -> headers.forEach { (name, value) -> h.add(name, value) } }
                .exchange()
                .returnResult(String::class.java)
        return Response(result.status.value(), result.responseHeaders, mapper.readTree(result.responseBody ?: "{}"))
    }

    /** The rules every problem details response follows (hub spec/error-format.md sections 1 and 6). */
    private fun assertProblem(
        response: Response,
        status: Int,
        code: String,
    ) {
        assertEquals(status, response.status)
        assertEquals(
            MediaType.parseMediaType(ProblemWriter.MEDIA_TYPE),
            response.headers.contentType?.let { MediaType(it.type, it.subtype) },
        )
        assertEquals("no-store", response.headers.cacheControl)
        assertEquals("urn:eolent:error:$code", response.body.get("type").stringValue())
        assertEquals(code, response.body.get("code").stringValue())
        assertEquals(status, response.body.get("status").intValue())
        assertNotNull(response.body.get("title"))
        assertTrue(
            response.body
                .get("traceId")
                .stringValue()
                .matches(Regex("[0-9a-f]{32}")),
        )
    }

    @Test
    fun `a module error is localized from Accept-Language, with its arguments as extension properties`() {
        val english = get("/api/v1/orders/closed")
        assertProblem(english, 409, "Shop.Orders.Closed")
        assertEquals("The order is closed", english.body.get("title").stringValue())
        assertEquals("Order A-1 is closed.", english.body.get("detail").stringValue())
        assertEquals("A-1", english.body.get("number").stringValue())
        assertEquals("en", english.headers.getFirst("Content-Language"))

        val czech = get("/api/v1/orders/closed", "Accept-Language" to "cs-CZ, en;q=0.5")
        assertProblem(czech, 409, "Shop.Orders.Closed")
        assertEquals("Objednávka A-1 je uzavřená.", czech.body.get("detail").stringValue())
        assertEquals("cs", czech.headers.getFirst("Content-Language"))
    }

    @Test
    fun `an argument that cannot be written as JSON is left out, and the response is still written`() {
        val response = get("/api/v1/orders/unwritable")
        assertProblem(response, 409, "Shop.Orders.Closed")
        assertEquals("A-2", response.body.get("number").stringValue())
        assertNull(response.body.get("order"))
    }

    @Test
    fun `the traceId is the trace id of the request's traceparent`() {
        val response = get("/api/v1/orders/missing", "traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        assertProblem(response, 404, "Eolent.NotFound")
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", response.body.get("traceId").stringValue())
        assertNull(response.body.get("detail"))
    }

    @Test
    fun `an error the container answers keeps the request's trace`() {
        val response = get("/api/v1/filter-fails", "traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        assertProblem(response, 500, "Eolent.Internal")
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", response.body.get("traceId").stringValue())
        assertFalse("filter failed" in response.body.toString())
    }

    @Test
    fun `a failure shows nothing of the exception`() {
        val response = get("/api/v1/orders/boom")
        assertProblem(response, 500, "Eolent.Internal")
        val text = response.body.toString()
        assertFalse("SELECT" in text || "secret" in text || "Repository" in text, text)
    }

    @Test
    fun `the application's own exception handlers run first, and a declared status keeps its status`() {
        val teapot =
            client
                .get()
                .uri("/api/v1/orders/teapot")
                .exchange()
                .returnResult(String::class.java)
        assertEquals(418, teapot.status.value())
        assertEquals("teapot", teapot.responseBody)
        assertProblem(get("/api/v1/orders/declared"), 409, "Eolent.BadRequest")
    }

    @Test
    fun `routing errors are problem details too`() {
        assertProblem(get("/api/v1/nowhere"), 404, "Eolent.NotFound")
        val wrongMethod =
            client
                .delete()
                .uri("/api/v1/count?n=1")
                .exchange()
                .returnResult(String::class.java)
        assertEquals(405, wrongMethod.status.value())
        assertEquals("GET", wrongMethod.responseHeaders.getFirst("Allow"))
        assertEquals("Eolent.MethodNotAllowed", mapper.readTree(wrongMethod.responseBody).get("code").stringValue())
    }

    @Test
    fun `a bad parameter, a malformed body and an unsupported media type are 400 and 415`() {
        val parameter = get("/api/v1/count?n=many")
        assertProblem(parameter, 400, "Eolent.Validation")
        assertEquals("Eolent.Validation.Invalid", parameter.body.at("/errors/0/code").stringValue())
        assertEquals("n", parameter.body.at("/errors/0/parameter").stringValue())

        fun post(
            contentType: MediaType,
            body: String,
        ) = client
            .post()
            .uri("/api/v1/orders")
            .contentType(contentType)
            .body(body)
            .exchange()
            .returnResult(String::class.java)

        val malformed = post(MediaType.APPLICATION_JSON, "{ not json")
        assertEquals(400, malformed.status.value())
        assertEquals("Eolent.Validation.Malformed", mapper.readTree(malformed.responseBody).at("/errors/0/code").stringValue())
        assertEquals(415, post(MediaType.TEXT_PLAIN, "hello").status.value())
    }

    @Test
    fun `the detail of a validation item is formatted with its arguments, and a message that cannot be is left out`() {
        val english = get("/api/v1/duplicate")
        assertProblem(english, 400, "Eolent.Validation")
        assertEquals(
            "An order with this number exists: 0190b7a0-0000-7000-8000-000000000001.",
            english.body.at("/errors/0/detail").stringValue(),
        )
        // The arguments of an item are not properties of the response.
        assertNull(english.body.get("existingId"))
        assertNull(english.body.at("/errors/0").get("existingId"))
        for (index in 1..3) {
            assertNotNull(english.body.at("/errors/$index").get("pointer"))
            assertNull(english.body.at("/errors/$index").get("detail"))
        }

        assertEquals(
            "Objednávka s tímto číslem existuje: 0190b7a0-0000-7000-8000-000000000001.",
            get("/api/v1/duplicate", "Accept-Language" to "cs").body.at("/errors/0/detail").stringValue(),
        )
    }

    @Test
    fun `validation items carry their pointer or parameter and a localized detail`() {
        val response = get("/api/v1/invalid", "Accept-Language" to "cs")
        assertProblem(response, 400, "Eolent.Validation")
        assertEquals("/email", response.body.at("/errors/0/pointer").stringValue())
        assertEquals("Hodnota je povinná.", response.body.at("/errors/0/detail").stringValue())
        assertEquals("sort", response.body.at("/errors/1/parameter").stringValue())
        assertNull(response.body.get("errorsTruncated"))
    }
}
