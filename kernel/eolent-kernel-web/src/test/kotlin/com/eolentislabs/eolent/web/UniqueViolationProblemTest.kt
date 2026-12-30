package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.persistence.UniqueRule
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.ResponseEntity
import org.springframework.test.web.servlet.client.RestTestClient
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(StationController::class)
open class UniqueViolationApplication {
    @Bean
    open fun uniqueRules(): UniqueRules =
        object : UniqueRules {
            override fun read(failure: Throwable): UniqueViolationException? =
                generateSequence(failure) { it.cause }
                    .filterIsInstance<SQLException>()
                    .firstOrNull()
                    ?.let { UniqueViolationException("ux_raw", failure) }

            override fun ruleOf(violation: UniqueViolationException): UniqueRule? =
                when (violation.constraintName) {
                    "ux_code" -> UniqueRule(listOf("code"), false)
                    "ux_hidden" -> UniqueRule(listOf("code", "secretNumber"), false)
                    "ux_expression" -> UniqueRule(null, false)
                    "ux_across" -> UniqueRule(listOf("code"), true)
                    else -> null
                }
        }
}

data class Station(
    val id: String,
    val code: String,
)

@RestController
class StationController {
    @PostMapping("/api/v1/stations/{rule}")
    fun create(
        @PathVariable rule: String,
    ): ResponseEntity<Station> =
        when (rule) {
            "raw" -> throw IllegalStateException(SQLException("Duplicate entry 'sent-value' for key 'stations.ux_raw'"))
            else -> throw UniqueViolationException(rule, SQLException("Duplicate entry 'sent-value' for key 'stations.$rule'"), "stations")
        }
}

@SpringBootTest(classes = [UniqueViolationApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@ExtendWith(OutputCaptureExtension::class)
class UniqueViolationProblemTest {
    @Autowired
    private lateinit var client: RestTestClient

    private val mapper = JsonMapper.builder().build()

    private fun post(
        rule: String,
        status: Int,
        language: String = "en",
    ): String {
        val body =
            client
                .post()
                .uri("/api/v1/stations/$rule")
                .header("Accept-Language", language)
                .exchange()
                .expectStatus()
                .isEqualTo(status)
                .expectBody(String::class.java)
                .returnResult()
                .responseBody!!
        // Nothing of the database: no value, no name of an index or a table.
        listOf("sent-value", "ux_", "stations.").forEach { assertFalse(it in body, "$it is in $body") }
        return body
    }

    @Test
    fun `a rule whose properties are all in the answer is named`() {
        val body = mapper.readTree(post("ux_code", 409))
        assertEquals("Eolent.Duplicate", body["code"].asString())
        assertEquals("""["code"]""", body["properties"].toString())
        assertEquals("Another record has the same code.", body["detail"].asString())
        assertEquals("Jiný záznam má stejnou hodnotu: code.", mapper.readTree(post("ux_code", 409, "cs"))["detail"].asString())
    }

    @Test
    fun `a property that is not in the answer, or an unknown rule, leaves the names out`() {
        for (rule in listOf("ux_hidden", "ux_expression", "ux_unknown", "raw")) {
            val body = mapper.readTree(post(rule, 409))
            assertEquals("Eolent.Duplicate", body["code"].asString())
            assertFalse(body.has("properties"), rule)
            assertFalse(body.has("detail"), rule)
        }
    }

    @Test
    fun `a rule across tenants is an internal error, logged without the value`(output: CapturedOutput) {
        assertEquals("Eolent.Internal", mapper.readTree(post("ux_across", 500))["code"].asString())
        assertFalse("sent-value" in output.all)
        assertEquals(true, "ux_across" in output.all)
    }
}
