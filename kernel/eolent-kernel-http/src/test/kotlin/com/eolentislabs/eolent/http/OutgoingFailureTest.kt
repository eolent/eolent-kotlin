package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.web.client.RestClient
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The four kinds of an outgoing failure, the caller's own cancellation, and the optional and conditional headers (hub
 * plan `client-of-an-outside-service`, decisions 4 and 5), against a stub server on loopback: the real connection, the
 * real interceptors and the real headers on the wire.
 */
class OutgoingFailureTest {
    /**
     * A stub HTTP/1.1 server on loopback: it reads the head of each request, records it and answers with the script's
     * text; [CLOSE] closes the connection without an answer, [HANG] answers never (until the test ends), [PARTIAL] sends a
     * head and the start of a longer body, then closes. With [waitForClose] it keeps the connection after an answer until
     * the client closes it, and records when ([closed]).
     */
    private class StubServer(
        private val waitForClose: Boolean = false,
        private val answer: (String) -> String,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val stop = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<String>()
        val arrived = ConcurrentLinkedQueue<Long>()
        val closed = ConcurrentLinkedQueue<Long>()
        val address = "http://127.0.0.1:${listener.localPort}/supplier"
        val port: Int = listener.localPort

        init {
            Thread.ofVirtual().start {
                while (!listener.isClosed) {
                    val socket = runCatching { listener.accept() }.getOrNull() ?: break
                    Thread.ofVirtual().start { serve(socket) }
                }
            }
        }

        private fun serve(socket: Socket) {
            socket.use {
                runCatching {
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.contains("\r\n\r\n")) {
                        val b = input.read()
                        if (b < 0) return
                        head.append(b.toChar())
                    }
                    val request = head.toString()
                    requests += request
                    arrived += System.nanoTime()
                    when (val text = answer(request)) {
                        HANG -> {
                            stop.await(HANG_SECONDS, TimeUnit.SECONDS)
                        }

                        CLOSE -> {
                            Unit
                        }

                        PARTIAL -> {
                            socket.getOutputStream().write(PARTIAL_ANSWER.toByteArray()).also { socket.getOutputStream().flush() }
                        }

                        else -> {
                            socket.getOutputStream().write(text.toByteArray(Charsets.UTF_8))
                            if (waitForClose) {
                                // The client's close is an end of stream or a reset.
                                try {
                                    while (input.read() >= 0) continue
                                } catch (_: java.io.IOException) {
                                    // a reset
                                }
                                closed += System.nanoTime()
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            stop.countDown()
            listener.close()
        }

        companion object {
            const val CLOSE = "close"
            const val HANG = "hang"
            const val PARTIAL = "partial"
            const val HANG_SECONDS = 10L
            const val PARTIAL_ANSWER = "HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nConnection: close\r\n\r\n{\"items\":["

            fun status(
                status: Int,
                body: String = "",
            ): String =
                "HTTP/1.1 $status Status\r\nContent-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"

            // The value of a header in the head of a recorded request, null when the request did not carry it.
            fun header(
                request: String,
                name: String,
            ): String? =
                request
                    .split("\r\n")
                    .drop(1)
                    .map { it.split(':', limit = 2) }
                    .firstOrNull { it.size == 2 && it[0].trim().equals(name, ignoreCase = true) }
                    ?.get(1)
                    ?.trim()
        }
    }

    private val servers = mutableListOf<StubServer>()

    @AfterEach
    fun stop() = servers.forEach { it.close() }

    private fun server(
        waitForClose: Boolean = false,
        answer: (String) -> String,
    ) = StubServer(waitForClose, answer).also { servers += it }

    private val settings =
        Settings(
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """{ "manifestVersion": "0.2", "name": "supplier", "version": "1.0.0", "settings": [
                        { "name": "Supplier.Api.BaseAddress", "valueType": "string", "scope": "tenant" },
                        { "name": "Supplier.Api.Token", "valueType": "string", "scope": "tenant" },
                        { "name": "Supplier.Api.Capabilities", "valueType": "string", "scope": "tenant" },
                        { "name": "Supplier.Api.TestMode", "valueType": "boolean", "scope": "tenant", "default": false } ] }""",
                        "supplier",
                    ),
                ),
            ),
            InMemorySettingStore(),
            Clock.systemUTC(),
        )

    private fun set(
        name: String,
        value: ManifestValue,
        tenant: UUID? = null,
    ) = settings.set(name, if (tenant == null) SettingLevel.GLOBAL else SettingLevel.TENANT, value, SettingContext(tenant))

    private fun clients(vararg exempt: StubServer) =
        EolentHttpClients(
            settings,
            addresses = OutgoingAddressPolicy(exempt.map { ExemptAddress("127.0.0.1", it.port) }, requireHttps = false),
        )

    private fun client(
        vararg exempt: StubServer,
        configure: OutgoingCallOptions.() -> Unit = {},
    ): RestClient =
        clients(*exempt).client("Supplier.Api") {
            baseAddressSetting = "Supplier.Api.BaseAddress"
            maxAttempts = 1
            configure()
        }

    private fun RestClient.products(tenant: UUID? = null): Int =
        TenantContext.run(tenant, null) {
            get()
                .uri("/products")
                .retrieve()
                .toBodilessEntity()
                .statusCode
                .value()
        }

    private fun failure(call: () -> Unit): OutgoingCallFailure {
        val thrown = runCatching { call() }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(OutgoingCallFailure::class.java)
        return thrown as OutgoingCallFailure
    }

    @Test
    fun `without a base address or a credential the kind is NotConfigured and nothing is sent`() {
        val server = server { StubServer.status(200) }
        val client = client(server) { authentication = OutgoingAuthentication.Bearer("Supplier.Api.Token") }

        val noAddress = failure { client.products() }
        assertThat(noAddress.kind).isEqualTo(OutgoingCallFailureKind.NotConfigured)
        assertThat(noAddress.message).contains("Supplier.Api.BaseAddress")

        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val noCredential = failure { client.products() }
        assertThat(noCredential.kind).isEqualTo(OutgoingCallFailureKind.NotConfigured)
        assertThat(noCredential.client).isEqualTo("Supplier.Api")
        assertThat(noCredential.message).contains("Supplier.Api.Token")
        // Uncaught, it is the answer it was before the kinds.
        assertThat(noCredential.type).isEqualTo(PlatformErrors.UNAVAILABLE)

        assertThat(server.requests).isEmpty()
    }

    @Test
    fun `a client without any base address is NotConfigured for a relative path`() {
        val client = EolentHttpClients().client("Supplier.Bare")

        val failure = failure { client.products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NotConfigured)
    }

    @Test
    fun `an open circuit is CircuitOpen and the server gets nothing more`() {
        val server = server { StubServer.status(500) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client =
            client(server) {
                circuitMinimumCalls = 2
                circuitOpenFor = Duration.ofMinutes(1)
            }
        for (i in 1..4) {
            val kind = runCatching { client.products() }.exceptionOrNull().let { (it as? OutgoingCallFailure)?.kind }
            if (kind == OutgoingCallFailureKind.CircuitOpen) break
            assertThat(kind).isEqualTo(OutgoingCallFailureKind.Refused)
        }
        val before = server.requests.size

        val failure = failure { client.products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.CircuitOpen)
        assertThat(failure.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(server.requests).hasSize(before)
    }

    // A client that retries and whose breaker opens on the first failure.
    private fun touchyClient(
        server: StubServer,
        configure: OutgoingCallOptions.() -> Unit = {},
    ): RestClient =
        client(server) {
            maxAttempts = 3
            retryBackoff = Duration.ofMillis(10)
            circuitMinimumCalls = 1
            circuitOpenFor = Duration.ofMinutes(1)
            configure()
        }

    @Test
    fun `a breaker that opens after the first attempt's 5xx returns that answer, never CircuitOpen`() {
        val body = """{"error":"BUSY"}"""
        val server = server { StubServer.status(503, body) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = touchyClient(server)

        val refused = failure { client.products() }
        assertThat(refused.kind).isEqualTo(OutgoingCallFailureKind.Refused)
        assertThat(refused.status).isEqualTo(503)
        assertThat(refused.responseBody).isEqualTo(body)
        assertThat(server.requests).hasSize(1)

        // exchange() gets the answer as it is, too (a fresh client, so its breaker is closed again).
        val status =
            touchyClient(server).get().uri("/products").exchange { _, response -> response.statusCode.value() }
        assertThat(status).isEqualTo(503)
        assertThat(server.requests).hasSize(2)
    }

    @Test
    fun `a breaker that opens after the first attempt's timeout is NoAnswer, never CircuitOpen`() {
        val server = server { StubServer.HANG }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = touchyClient(server) { attemptTimeout = Duration.ofMillis(300) }

        val failure = failure { client.products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NoAnswer)
        assertThat(failure.cause).isInstanceOf(SocketTimeoutException::class.java)
        assertThat(server.requests).hasSize(1)
    }

    @Test
    fun `a breaker already open before the call is CircuitOpen and the server gets no request`() {
        val server = server { StubServer.status(500) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = touchyClient(server)
        assertThat(failure { client.products() }.kind).isEqualTo(OutgoingCallFailureKind.Refused)
        val before = server.requests.size

        val failure = failure { client.products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.CircuitOpen)
        assertThat(failure.cause).isInstanceOf(CallNotPermittedException::class.java)
        assertThat(server.requests).hasSize(before)
    }

    @Test
    fun `a 5xx answer kept for the next attempt releases its connection before the wait`() {
        val server = server(waitForClose = true) { StubServer.status(503, """{"error":"BUSY"}""") }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client =
            client(server) {
                maxAttempts = 2
                retryBackoff = Duration.ofMillis(800)
                circuitBreaker = false
            }

        assertThat(failure { client.products() }.status).isEqualTo(503)

        // The wait is at least 400 ms (800 ms, randomized by half): the first connection was closed well before the second
        // attempt, not held through the wait.
        val firstClosed = server.closed.first()
        val secondArrived = server.arrived.toList()[1]
        assertThat(Duration.ofNanos(secondArrived - firstClosed)).isGreaterThan(Duration.ofMillis(250))
    }

    @Test
    fun `a server that does not answer in time is NoAnswer after the request left`() {
        val server = server { StubServer.HANG }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client =
            client(server) {
                attemptTimeout = Duration.ofMillis(300)
                totalTimeout = Duration.ofMillis(300)
            }

        val failure = failure { client.products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NoAnswer)
        assertThat(failure.cause).isInstanceOf(SocketTimeoutException::class.java)
        assertThat(server.requests).hasSize(1)
    }

    @Test
    fun `a connection lost after the request left is NoAnswer with the connection error inside`() {
        val server = server { StubServer.CLOSE }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))

        val failure = failure { client(server).products() }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NoAnswer)
        assertThat(failure.cause).isInstanceOf(java.io.IOException::class.java).isNotInstanceOf(OutgoingCallFailure::class.java)
        assertThat(server.requests).isNotEmpty()
    }

    @Test
    fun `a connection lost while the body is read is NoAnswer too`() {
        val server = server { StubServer.PARTIAL }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server)

        val failure =
            failure {
                client
                    .get()
                    .uri("/products")
                    .retrieve()
                    .body(String::class.java)
            }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NoAnswer)
    }

    @Test
    fun `a refusal is Refused with status and body, the request's own onStatus wins, and exchange gets the answer`() {
        val body = """{"error":"UNAVAILABILITY_ID_INVALID","message":"The hold expired"}"""
        val server = server { StubServer.status(409, body) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server)

        val refused =
            failure {
                client
                    .post()
                    .uri("/bookings?token=query-secret")
                    .body("{}")
                    .retrieve()
                    .toBodilessEntity()
            }
        assertThat(refused.kind).isEqualTo(OutgoingCallFailureKind.Refused)
        assertThat(refused.status).isEqualTo(409)
        assertThat(refused.responseBody).isEqualTo(body)
        assertThat(refused.client).isEqualTo("Supplier.Api")
        assertThat(refused.message).contains("POST /supplier/bookings").doesNotContain("query-secret").doesNotContain("UNAVAILABILITY")

        val mapped =
            client
                .post()
                .uri("/bookings")
                .body("{}")
                .retrieve()
                .onStatus({ it.value() == 409 }) { _, _ -> }
                .toBodilessEntity()
        assertThat(mapped.statusCode.value()).isEqualTo(409)

        val again =
            failure {
                client
                    .post()
                    .uri("/bookings")
                    .body("{}")
                    .exchange { request, response ->
                        assertThat(response.statusCode.value()).isEqualTo(409)
                        OutgoingResponses.ensureSuccessOrThrow(response, request)
                    }
            }
        assertThat(again.kind).isEqualTo(OutgoingCallFailureKind.Refused)
        assertThat(again.responseBody).isEqualTo(body)
        assertThat(again.client).isEqualTo("Supplier.Api")
    }

    @Test
    fun `the caller's own cancellation stays a cancellation`() {
        val server = server { StubServer.HANG }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server) { attemptTimeout = Duration.ofSeconds(5) }
        val thrown = AtomicReference<Throwable?>()
        val interrupted = AtomicReference(false)
        val caller =
            Thread.ofVirtual().start {
                thrown.set(runCatching { client.products() }.exceptionOrNull())
                interrupted.set(Thread.currentThread().isInterrupted)
            }
        while (server.requests.isEmpty() && caller.isAlive) Thread.sleep(10)
        val started = System.nanoTime()
        caller.interrupt()
        caller.join(Duration.ofSeconds(4))

        assertThat(caller.isAlive).isFalse()
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3))
        assertThat(thrown.get()).isNotNull()
        assertThat(generateSequence(thrown.get()) { it.cause }.toList()).noneMatch { it is OutgoingCallFailure }
        assertThat(interrupted.get()).isTrue()
    }

    @Test
    fun `an optional header without a value is sent empty, and with its value once it is set`() {
        val server = server { StubServer.status(200) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server) { optionalHeaderSettings["Octo-Capabilities"] = "Supplier.Api.Capabilities" }

        assertThat(client.products(TENANT_A)).isEqualTo(200)
        set("Supplier.Api.Capabilities", ManifestValue.Text("octo/pricing"), TENANT_A)
        assertThat(client.products(TENANT_A)).isEqualTo(200)

        val requests = server.requests.toList()
        assertThat(StubServer.header(requests[0], "Octo-Capabilities")).isEqualTo("")
        assertThat(StubServer.header(requests[1], "Octo-Capabilities")).isEqualTo("octo/pricing")
    }

    @Test
    fun `a conditional header is sent only while its setting is true for the tenant of the call`() {
        val server = server { StubServer.status(200) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server) { conditionalHeaders += ConditionalHeader("Octo-Env", "test", "Supplier.Api.TestMode") }
        set("Supplier.Api.TestMode", ManifestValue.Bool(true), TENANT_A)

        client.products(TENANT_A)
        client.products(TENANT_B)
        set("Supplier.Api.TestMode", ManifestValue.Bool(false), TENANT_A)
        client.products(TENANT_A)

        assertThat(server.requests.map { StubServer.header(it, "Octo-Env") }).containsExactly("test", null, null)
    }

    @Test
    fun `a conditional header whose setting is not a declared boolean is NotConfigured and sends nothing`() {
        val server = server { StubServer.status(200) }
        set("Supplier.Api.BaseAddress", ManifestValue.Text(server.address))
        val client = client(server) { conditionalHeaders += ConditionalHeader("Octo-Env", "test", "Supplier.Api.TestMod") }

        val failure = failure { client.products(TENANT_A) }

        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NotConfigured)
        assertThat(failure.message).contains("Supplier.Api.TestMod")
        assertThat(server.requests).isEmpty()
    }

    @Test
    fun `a header named twice across the header options is refused when the client is created`() {
        assertThatThrownBy {
            clients().client("Supplier.Api") {
                baseAddressSetting = "Supplier.Api.BaseAddress"
                headers["Octo-Env"] = "live"
                conditionalHeaders += ConditionalHeader("octo-env", "test", "Supplier.Api.TestMode")
            }
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("twice")
        assertThatThrownBy {
            clients().client("Supplier.Api") {
                baseAddressSetting = "Supplier.Api.BaseAddress"
                headerSettings["Octo-Capabilities"] = "Supplier.Api.Capabilities"
                optionalHeaderSettings["Octo-Capabilities"] = "Supplier.Api.Capabilities"
            }
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private companion object {
        val TENANT_A: UUID = UUID.fromString("0c7d2e4f-0000-4000-8000-00000000000a")
        val TENANT_B: UUID = UUID.fromString("0c7d2e4f-0000-4000-8000-00000000000b")
    }
}
