package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.web.client.RestClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.time.Clock
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The credentials and headers the kernel adds to outgoing calls (hub plan docs/plans/outgoing-client-auth.md). */
class OutgoingCredentialsTest {
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
            it.createContext("/") { exchange ->
                seen += exchange.requestHeaders.mapKeys { (k, _) -> k.lowercase() }.mapValues { (_, v) -> v.joinToString(",") }
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            it.start()
        }
    private val seen = ConcurrentLinkedQueue<Map<String, String>>()
    private val base = "http://127.0.0.1:${server.address.port}/octo"
    private val local = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", server.address.port)), requireHttps = false)

    @AfterEach
    fun stop() = server.stop(0)

    private object Prefix : SecretProtector {
        override fun protect(
            purpose: String,
            value: String,
        ) = "protected:$value"

        override fun unprotect(
            purpose: String,
            protected: String,
        ) = protected.removePrefix("protected:")

        override fun needsReencryption(protected: String) = false
    }

    private fun settings(): Settings {
        val modules =
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """{ "manifestVersion": "0.2", "name": "booking", "version": "1.0.0", "settings": [
                        { "name": "Booking.Supplier.BaseAddress", "valueType": "string", "scope": "tenant", "default": "$base" },
                        { "name": "Booking.Supplier.ApiKey", "valueType": "secret", "scope": "tenant" },
                        { "name": "Booking.Supplier.User", "valueType": "string", "scope": "tenant" },
                        { "name": "Booking.Supplier.Capabilities", "valueType": "string", "scope": "tenant",
                          "default": "octo/pricing" } ] }""",
                        "booking",
                    ),
                ),
            )
        return Settings(modules, InMemorySettingStore(), Clock.systemUTC(), secrets = Prefix)
    }

    private fun Settings.put(
        name: String,
        value: String,
        tenant: UUID? = null,
    ) = set(name, if (tenant == null) SettingLevel.GLOBAL else SettingLevel.TENANT, ManifestValue.Text(value), SettingContext(tenant))

    private fun client(
        settings: Settings,
        policy: OutgoingAddressPolicy = local,
        configure: OutgoingCallOptions.() -> Unit,
    ): RestClient =
        EolentHttpClients(settings, addresses = policy).client("Booking.Supplier") {
            baseAddressSetting = "Booking.Supplier.BaseAddress"
            maxAttempts = 1
            configure()
        }

    private fun RestClient.call(
        uri: String = "/products",
        tenant: UUID? = null,
        headers: Map<String, String> = emptyMap(),
    ) {
        TenantContext.run(tenant, null) {
            get()
                .uri(uri)
                .headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }
                .retrieve()
                .toBodilessEntity()
        }
    }

    private val last get() = seen.last()

    @Test
    fun `bearer sends the key of the tenant of the call, and a changed key is used by the next call`() {
        val settings = settings()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        settings.put("Booking.Supplier.ApiKey", KEY, a)
        settings.put("Booking.Supplier.ApiKey", "key-of-tenant-b-0002", b)
        val client = client(settings) { authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey") }

        client.call(tenant = a)
        assertThat(last["authorization"]).isEqualTo("Bearer $KEY")
        client.call(tenant = b)
        assertThat(last["authorization"]).isEqualTo("Bearer key-of-tenant-b-0002")
        settings.put("Booking.Supplier.ApiKey", "key-of-tenant-a-0003", a)
        client.call(tenant = a)
        assertThat(last["authorization"]).isEqualTo("Bearer key-of-tenant-a-0003")
    }

    @Test
    fun `an API key header sends the value as it is, and basic sends user and password`() {
        val settings = settings()
        settings.put("Booking.Supplier.ApiKey", KEY)
        settings.put("Booking.Supplier.User", "reseller")
        client(settings) { authentication = OutgoingAuthentication.ApiKeyHeader("Booking.Supplier.ApiKey", "X-Supplier-Key") }.call()
        assertThat(last["x-supplier-key"]).isEqualTo(KEY)
        assertThat(last).doesNotContainKey("authorization")

        client(settings) { authentication = OutgoingAuthentication.Basic("Booking.Supplier.User", "Booking.Supplier.ApiKey") }.call()
        assertThat(last["authorization"]).isEqualTo("Basic " + Base64.getEncoder().encodeToString("reseller:$KEY".toByteArray()))
    }

    @Test
    fun `a missing credential sends nothing and names the setting but no value`() {
        val settings = settings()
        settings.put("Booking.Supplier.User", "reseller-user-name")
        val client = client(settings) { authentication = OutgoingAuthentication.Basic("Booking.Supplier.User", "Booking.Supplier.ApiKey") }

        val failure = runCatching { client.call() }.exceptionOrNull()

        assertThat(failure).isInstanceOf(OutgoingCallFailure::class.java)
        // Uncaught, it is still 503 Eolent.Unavailable, as before the kinds.
        assertThat((failure as OutgoingCallFailure).type).isEqualTo(PlatformErrors.UNAVAILABLE)
        assertThat(failure.kind).isEqualTo(OutgoingCallFailureKind.NotConfigured)
        assertThat(failure.message).contains("Booking.Supplier.ApiKey").doesNotContain("reseller-user-name")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `another origin gets no credential and no secret header, but the fixed headers`() {
        val settings = settings()
        settings.put("Booking.Supplier.ApiKey", KEY)
        // The base address names another port of the same host, so the loopback server is another origin.
        settings.put("Booking.Supplier.BaseAddress", "http://127.0.0.1:${server.address.port + 1}/octo")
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
            val client =
                client(settings) {
                    authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey")
                    headers["Octo-Env"] = "test"
                    headerSettings["X-Secret-Echo"] = "Booking.Supplier.ApiKey"
                    headerSettings["Octo-Capabilities"] = "Booking.Supplier.Capabilities"
                }
            client.call(uri = "http://127.0.0.1:${server.address.port}/octo/products")
            client.call(uri = "http://127.0.0.1:${server.address.port}/octo/products")
        } finally {
            logger.removeHandler(handler)
        }

        assertThat(last).doesNotContainKey("authorization").doesNotContainKey("x-secret-echo").doesNotContainKey("octo-capabilities")
        assertThat(last["octo-env"]).isEqualTo("test")
        assertThat(lines.filter { it.contains("outside its base address") }).hasSize(1)
        assertThat(lines).noneMatch { it.contains(KEY) }
    }

    @Test
    fun `a credential over http is refused when https is required`() {
        val settings = settings()
        settings.put("Booking.Supplier.ApiKey", KEY)
        val strict = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", server.address.port)), requireHttps = true)
        val client = client(settings, strict) { authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey") }

        assertThatThrownBy { client.call() }.isInstanceOf(OutgoingCallFailure::class.java).hasMessageContaining("https")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `header settings and fixed headers are sent, and a header the request carries wins without reading its setting`() {
        val settings = settings()
        val client =
            client(settings) {
                authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey")
                headers["Octo-Env"] = "test"
                headerSettings["Octo-Capabilities"] = "Booking.Supplier.Capabilities"
            }

        // No key is set yet: a request that brings its own Authorization does not read the setting, so it does not fail.
        client.call(headers = mapOf("Authorization" to "Bearer own-value", "Octo-Env" to "live"))
        assertThat(last["authorization"]).isEqualTo("Bearer own-value")
        assertThat(last["octo-env"]).isEqualTo("live")

        settings.put("Booking.Supplier.ApiKey", KEY)
        client.call()
        assertThat(last["octo-capabilities"]).isEqualTo("octo/pricing")
        assertThat(last["octo-env"]).isEqualTo("test")
        assertThat(last["authorization"]).isEqualTo("Bearer $KEY")
    }

    @Test
    fun `a tenant that sets the base address gets only its own credential, never the deployment's`() {
        val settings = settings()
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        settings.put("Booking.Supplier.ApiKey", "deployment-key-0001")
        // Tenant a points the client at its own address (the loopback server under another name).
        settings.put("Booking.Supplier.BaseAddress", "http://localhost:${server.address.port}/octo", a)
        val client = client(settings) { authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey") }

        val failure = runCatching { client.call(tenant = a) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(OutgoingCallFailure::class.java)
        assertThat(failure!!.message).contains("set by the tenant").doesNotContain("deployment-key-0001")
        assertThat(seen).isEmpty()

        // The deployment's address still gets the deployment's key; the tenant's own key goes to the tenant's address.
        client.call(tenant = b)
        assertThat(last["authorization"]).isEqualTo("Bearer deployment-key-0001")
        settings.put("Booking.Supplier.ApiKey", KEY, a)
        client.call(tenant = a)
        assertThat(last["authorization"]).isEqualTo("Bearer $KEY")
    }

    @Test
    fun `a tenant address gets no setting of the authentication from the deployment, even a plain one`() {
        val settings = settings()
        val a = UUID.randomUUID()
        settings.put("Booking.Supplier.User", "deployment-user")
        settings.put("Booking.Supplier.ApiKey", KEY, a)
        settings.put("Booking.Supplier.BaseAddress", "http://localhost:${server.address.port}/octo", a)
        val client = client(settings) { authentication = OutgoingAuthentication.Basic("Booking.Supplier.User", "Booking.Supplier.ApiKey") }

        val failure = runCatching { client.call(tenant = a) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(OutgoingCallFailure::class.java)
        assertThat(failure!!.message).contains("Booking.Supplier.User")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `a plain header setting is a credential on a tenant address and over http`() {
        val settings = settings()
        val a = UUID.randomUUID()
        settings.put("Booking.Supplier.User", "deployment-token")
        settings.put("Booking.Supplier.BaseAddress", "http://localhost:${server.address.port}/octo", a)
        val client = client(settings) { headerSettings["X-Token"] = "Booking.Supplier.User" }

        val tenant = runCatching { client.call(tenant = a) }.exceptionOrNull()
        assertThat(tenant).isInstanceOf(OutgoingCallFailure::class.java)
        assertThat(tenant!!.message).contains("set by the tenant")

        val strict = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", server.address.port)), requireHttps = true)
        val overHttp = runCatching { client(settings, strict) { headerSettings["X-Token"] = "Booking.Supplier.User" }.call() }
        assertThat(overHttp.exceptionOrNull()).isInstanceOf(OutgoingCallFailure::class.java).hasMessageContaining("https")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `a credential without a base address is refused when the client is made`() {
        assertThatThrownBy {
            EolentHttpClients(settings(), addresses = local).client("bad") {
                authentication = OutgoingAuthentication.Bearer("Booking.Supplier.ApiKey")
            }
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the origin compares scheme, host and port`() {
        val base = URI.create("https://supplier.example.com/octo")
        assertThat(OutgoingCredentials.sameOrigin(base, URI.create("https://supplier.example.com:443/other"))).isTrue()
        assertThat(OutgoingCredentials.sameOrigin(base, URI.create("http://supplier.example.com/octo"))).isFalse()
        assertThat(OutgoingCredentials.sameOrigin(base, URI.create("https://supplier.example.com:8443/octo"))).isFalse()
        assertThat(OutgoingCredentials.sameOrigin(base, URI.create("https://elsewhere.example.com/octo"))).isFalse()
    }

    private companion object {
        const val KEY = "key-of-tenant-a-0001"
    }
}
