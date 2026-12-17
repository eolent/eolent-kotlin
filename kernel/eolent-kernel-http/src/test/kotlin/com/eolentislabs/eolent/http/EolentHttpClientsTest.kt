package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The outgoing-call convention (docs/integrations.md), against a recorded outside service on loopback. */
class EolentHttpClientsTest {
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
            // Requests in parallel, as a real service answers them: a slow answer does not hold the next attempt.
            it.executor =
                java.util.concurrent.Executors
                    .newVirtualThreadPerTaskExecutor()
            it.start()
        }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val calls = AtomicInteger()
    private val local = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", server.address.port)), requireHttps = false)

    @AfterEach
    fun stop() = server.stop(0)

    private fun answer(
        path: String,
        handler: (HttpExchange, Int) -> Unit,
    ) {
        server.createContext(path) { exchange -> handler(exchange, calls.incrementAndGet()) }
    }

    private fun HttpExchange.reply(
        status: Int,
        body: String = "",
    ) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
        close()
    }

    private fun clients(settings: Settings? = null) = EolentHttpClients(settings, addresses = local)

    private fun options(): OutgoingCallOptions.() -> Unit =
        {
            baseUrl = base
            retryBackoff = Duration.ofMillis(5)
        }

    @Test
    fun `a GET is retried after a 5xx and a timeout, and answers when the service recovers`() {
        answer("/rates") { exchange, n ->
            when (n) {
                1 -> exchange.reply(503)
                2 -> Thread.sleep(400).also { exchange.reply(200, "late") }
                else -> exchange.reply(200, "1 EUR = 25.10 CZK")
            }
        }
        val client =
            clients().client("cnb") {
                options()()
                attemptTimeout = Duration.ofMillis(200)
            }
        assertThat(
            client
                .get()
                .uri("/rates")
                .retrieve()
                .body(String::class.java),
        ).isEqualTo("1 EUR = 25.10 CZK")
        assertThat(calls.get()).isEqualTo(3)
    }

    @Test
    fun `a plain POST is never repeated, one with the service's idempotency key is`() {
        answer("/orders") { exchange, _ -> exchange.reply(502) }
        val client = clients().client("shop", options())
        val plain =
            assertThatThrownBy {
                client
                    .post()
                    .uri("/orders")
                    .body("{}")
                    .retrieve()
                    .toBodilessEntity()
            }
        // The last 5xx is the answer, refused with its status.
        plain
            .isInstanceOf(
                OutgoingCallFailure::class.java,
            ).extracting("kind", "status")
            .containsExactly(OutgoingCallFailureKind.Refused, 502)
        assertThat(calls.get()).isEqualTo(1)
        calls.set(0)
        assertThatThrownBy {
            client
                .post()
                .uri("/orders")
                .attribute(OutgoingCalls.RETRYABLE, true)
                .body("{}")
                .retrieve()
                .toBodilessEntity()
        }.isInstanceOf(OutgoingCallFailure::class.java)
        assertThat(calls.get()).isEqualTo(3)
    }

    @Test
    fun `a service that cannot answer is Refused, 503 Unavailable when not caught, and its body is not in the message`() {
        answer("/check") { exchange, _ -> exchange.reply(500, "stack trace of the outside service") }
        val failure =
            runCatching {
                clients()
                    .client(
                        "vies",
                        options(),
                    ).get()
                    .uri("/check")
                    .retrieve()
                    .body(String::class.java)
            }.exceptionOrNull()
        assertThat(failure).isInstanceOf(OutgoingCallFailure::class.java)
        assertThat((failure as OutgoingCallFailure).type).isEqualTo(PlatformErrors.UNAVAILABLE)
        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.Refused)
        assertThat(failure.status).isEqualTo(500)
        assertThat(failure.responseBody).isEqualTo("stack trace of the outside service")
        assertThat(failure.toString() + failure.message).doesNotContain("stack trace")
    }

    @Test
    fun `a 4xx is the caller's to map, not a failure of the service`() {
        answer("/missing") { exchange, _ -> exchange.reply(404) }
        val response =
            clients()
                .client(
                    "ares",
                    options(),
                ).get()
                .uri("/missing")
                .retrieve()
                .onStatus({ true }) { _, _ -> }
                .toBodilessEntity()
        assertThat(response.statusCode.value()).isEqualTo(404)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `the circuit opens after repeated failures and refuses calls without sending them`() {
        answer("/down") { exchange, _ -> exchange.reply(503) }
        val client =
            clients().client("bank") {
                options()()
                maxAttempts = 1
                circuitMinimumCalls = 4
                circuitOpenFor = Duration.ofMinutes(1)
            }
        repeat(4) {
            val _ =
                runCatching {
                    client
                        .get()
                        .uri("/down")
                        .retrieve()
                        .toBodilessEntity()
                }
        }
        assertThat(calls.get()).isEqualTo(4)
        val refused =
            runCatching {
                client
                    .get()
                    .uri("/down")
                    .retrieve()
                    .toBodilessEntity()
            }.exceptionOrNull()
        assertThat(refused).isInstanceOf(OutgoingCallFailure::class.java).hasMessageContaining("circuit")
        assertThat((refused as OutgoingCallFailure).kind).isEqualTo(OutgoingCallFailureKind.CircuitOpen)
        assertThat(refused.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(refused.client).isEqualTo("bank")
        assertThat(calls.get()).isEqualTo(4)
    }

    @Test
    fun `the base address comes from a setting, read at every call`() {
        answer("/a") { exchange, _ -> exchange.reply(200, "a") }
        val modules =
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """{ "manifestVersion": "0.2", "name": "rates", "version": "1.0.0",
                        "settings": [ { "name": "Rates.Cnb.BaseAddress", "valueType": "string", "default": "http://unused.invalid" } ] }""",
                        "rates",
                    ),
                ),
            )
        val settings = Settings(modules, InMemorySettingStore(), Clock.systemUTC())
        settings.set("Rates.Cnb.BaseAddress", SettingLevel.GLOBAL, ManifestValue.Text(base))
        val client = clients(settings).client("cnb") { baseAddressSetting = "Rates.Cnb.BaseAddress" }
        assertThat(
            client
                .get()
                .uri("/a")
                .retrieve()
                .body(String::class.java),
        ).isEqualTo("a")
    }

    @Test
    fun `one log line per attempt, without the query, headers or body`() {
        answer("/q") { exchange, _ -> exchange.reply(200, "ok") }
        val lines = ConcurrentLinkedQueue<String>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    lines += record.message
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger(EolentHttpClients::class.java.name)
        logger.addHandler(handler)
        try {
            clients()
                .client(
                    "cnb",
                    options(),
                ).get()
                .uri("/q?apikey=s3cr3t")
                .header("Authorization", "Bearer s3cr3t")
                .retrieve()
                .toBodilessEntity()
        } finally {
            logger.removeHandler(handler)
        }
        assertThat(lines).hasSize(1)
        assertThat(lines.single()).contains("client=cnb", "method=GET", "path=/q", "outcome=200", "attempt=1").doesNotContain("s3cr3t")
    }

    @Test
    fun `redirects are never followed`() {
        answer("/moved") { exchange, _ ->
            exchange.responseHeaders.add("Location", "http://169.254.169.254/latest/meta-data")
            exchange.reply(302)
        }
        val response =
            clients()
                .client("x", options())
                .get()
                .uri("/moved")
                .retrieve()
                .onStatus({ true }) { _, _ -> }
                .toBodilessEntity()
        assertThat(response.statusCode.value()).isEqualTo(302)
    }

    @Test
    fun `the address check refuses internal addresses, pins what passed, and exempts only named pairs`() {
        val names =
            mapOf(
                "loopback.test" to "127.0.0.1",
                "private.test" to "10.0.0.1",
                "metadata.test" to "169.254.169.254",
                "v6.test" to "::1",
                "mapped.test" to "::ffff:127.0.0.1",
                "public.test" to "93.184.215.14",
            )
        val policy =
            OutgoingAddressPolicy(dns = { host ->
                arrayOf(InetAddress.getByName(names[host] ?: throw java.net.UnknownHostException(host)))
            })
        for (host in names.keys - "public.test") {
            assertThatThrownBy {
                policy.check(
                    URI("https://$host/hook"),
                )
            }.describedAs(host).isInstanceOf(RefusedAddressException::class.java)
            assertThatThrownBy { policy.resolver.resolve(host) }.describedAs(host).isInstanceOf(RefusedAddressException::class.java)
        }
        policy.check(URI("https://public.test/hook"))
        assertThat(policy.resolver.resolve("public.test").single()).isInstanceOf(Inet4Address::class.java)
        assertThatThrownBy { policy.check(URI("http://public.test/hook")) }.hasMessageContaining("https")
        assertThatThrownBy { policy.check(URI("https://user:pw@public.test/hook")) }.isInstanceOf(RefusedAddressException::class.java)
        assertThatThrownBy { policy.checkInput("not an address", "/url") }.isInstanceOf(ValidationException::class.java)
        for (address in listOf(
            "0.0.0.0",
            "100.64.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "fc00::1",
            "fe80::1",
            "64:ff9b::10.0.0.1",
            "2002:a00:1::1",
            "2001:0:4136:e378:8000:63bf:f5ff:fffe",
            "224.0.0.1",
        )) {
            assertThat(OutgoingAddressPolicy.isPublic(InetAddress.getByName(address))).describedAs(address).isFalse()
        }
        assertThat(OutgoingAddressPolicy.isPublic(InetAddress.getByName("2606:4700::1111"))).isTrue()
    }

    @Test
    fun `a checked client refuses a loopback service unless it is exempted`() {
        answer("/hook") { exchange, _ -> exchange.reply(204) }
        val strict = EolentHttpClients(addresses = OutgoingAddressPolicy(requireHttps = false))
        assertThatThrownBy {
            strict
                .client("hook") {
                    options()()
                    checkAddresses = true
                }.post()
                .uri("/hook")
                .retrieve()
                .toBodilessEntity()
        }.isInstanceOf(OutgoingCallFailure::class.java).extracting("kind").isEqualTo(OutgoingCallFailureKind.NotConfigured)
        assertThat(calls.get()).isEqualTo(0)
        clients()
            .client("hook") {
                options()()
                checkAddresses = true
            }.post()
            .uri("/hook")
            .retrieve()
            .toBodilessEntity()
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `a host that turns internal at connection time is refused as 503, and the circuit stays closed`() {
        answer("/hook") { exchange, _ -> exchange.reply(204) }
        // The check sees a public address; every later lookup, the connection's, answers loopback (DNS rebinding).
        val lookups = AtomicInteger()
        val dns: (String) -> Array<InetAddress> = {
            if (lookups.getAndIncrement() % 2 == 0) arrayOf(InetAddress.getByName("1.1.1.1")) else arrayOf(InetAddress.getLoopbackAddress())
        }
        val client =
            EolentHttpClients(addresses = OutgoingAddressPolicy(requireHttps = false, dns = dns)).client("rebind") {
                options()()
                baseUrl = "http://rebind.example:${server.address.port}"
                checkAddresses = true
            }
        // More calls than the circuit's minimum (10): were refusals failures of the service, the last ones would meet an
        // open circuit (kind CircuitOpen) instead of the refusal. The answer names no internal address.
        repeat(REBIND_CALLS) {
            assertThatThrownBy {
                client
                    .get()
                    .uri("/hook")
                    .retrieve()
                    .toBodilessEntity()
            }.isInstanceOf(OutgoingCallFailure::class.java)
                .hasMessage("The address of the service of the client \"rebind\" is refused; the call was not sent.")
                .extracting("kind")
                .isEqualTo(OutgoingCallFailureKind.NotConfigured)
        }
        assertThat(calls.get()).isEqualTo(0)
    }

    @Test
    fun `a call's span names the address without its query`() {
        answer("/rates") { exchange, _ -> exchange.reply(200, "{}") }
        val tags = ConcurrentLinkedQueue<String>()
        val registry =
            io.micrometer.observation.ObservationRegistry.create().also {
                it.observationConfig().observationHandler(
                    object : io.micrometer.observation.ObservationHandler<io.micrometer.observation.Observation.Context> {
                        override fun supportsContext(context: io.micrometer.observation.Observation.Context) = true

                        override fun onStop(context: io.micrometer.observation.Observation.Context) {
                            (context.lowCardinalityKeyValues + context.highCardinalityKeyValues).forEach { tags += "${it.key}=${it.value}" }
                        }
                    },
                )
            }
        EolentHttpClients(observations = registry, addresses = local)
            .client("rates", options())
            .get()
            .uri("/rates?key=s3cret-key")
            .retrieve()
            .toBodilessEntity()
        assertThat(tags).anyMatch { it.startsWith("http.url=") && it.endsWith("/rates") }
        assertThat(tags).noneMatch { it.contains("s3cret-key") }
    }

    private companion object {
        const val REBIND_CALLS = 12
    }
}
