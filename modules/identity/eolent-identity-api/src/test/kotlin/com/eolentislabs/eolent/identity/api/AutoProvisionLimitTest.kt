package com.eolentislabs.eolent.identity.api

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.client.RestTestClient
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Over the limit of auto-provisioning a person is told to try later, not refused as unknown. */
@SpringBootTest(
    classes = [IdentityTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["eolent.identity.sign-in.auto-provision=true", "eolent.identity.sign-in.auto-provision-limit-per-minute=1"],
)
@AutoConfigureRestTestClient
class AutoProvisionLimitTest
    @Autowired
    constructor(
        private val client: RestTestClient,
    ) {
        private fun access(
            token: String,
            path: String = "/api/v1/me/access",
        ): Pair<Int, String> {
            val result =
                client
                    .get()
                    .uri(path)
                    .headers { it.setBearerAuth(token) }
                    .exchange()
                    .returnResult(String::class.java)
            return result.status.value() to result.responseBody.orEmpty()
        }

        @Test
        fun `the second new person of the minute is answered 429, and a known one still signs in`() {
            val first = providerToken("kim-${UUID.randomUUID()}", "kim-${UUID.randomUUID()}@alpha.example", verified = true)
            assertEquals(200, access(first).first)
            val (status, body) =
                access(
                    providerToken("lea-${UUID.randomUUID()}", "lea-${UUID.randomUUID()}@alpha.example", verified = true),
                )
            assertEquals(429, status)
            assertTrue("Eolent.RateLimited" in body, body)
            assertEquals(200, access(first).first, "a user that exists spends nothing")
            val another = providerToken("max-${UUID.randomUUID()}", "max-${UUID.randomUUID()}@alpha.example", verified = true)
            assertEquals(200, access(another, "/health/live").first, "a request that needs no caller answers as without a token")
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = TestDatabase.register(registry)
        }
    }
