package com.eolentislabs.eolent.http

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The warning for a configured proxy that a checked client does not use. */
class ConfiguredProxyTest {
    @ParameterizedTest
    @CsvSource(
        "https://git.example.test/, HTTPS_PROXY, , true",
        "https://git.example.test/, https_proxy, , true",
        "http://git.example.test/, HTTP_PROXY, , true",
        "http://git.example.test/, HTTPS_PROXY, , false",
        "https://git.example.test/, HTTP_PROXY, , false",
        "https://git.example.test/, HTTPS_PROXY, *, false",
        "https://git.example.test/, HTTPS_PROXY, git.example.test, false",
        "https://git.example.test/, HTTPS_PROXY, .example.test, false",
        "https://git.example.test/, HTTPS_PROXY, 'other.test, example.test', false",
        "https://git.example.test/, HTTPS_PROXY, git.example.test:443, false",
        "https://git.example.test/, HTTPS_PROXY, git.example.test:8443, true",
        "https://git.example.test/, HTTPS_PROXY, ample.test, true",
        "https://127.0.0.1/, HTTPS_PROXY, , false",
        "https://127.example.test/, HTTPS_PROXY, , true",
        "https://127.255.255.255/, HTTPS_PROXY, , false",
        // Not an address: java.net.URI gives it no host, so there is nothing to warn about.
        "https://127.999.1.1/, HTTPS_PROXY, , false",
        "https://127.0.0.1.example.test/, HTTPS_PROXY, , true",
    )
    fun `the environment's proxy applies unless NO_PROXY excludes the target`(
        target: String,
        variable: String,
        noProxy: String?,
        applies: Boolean,
    ) {
        val env = mapOf(variable to "http://user:secret@proxy.test:3128", "NO_PROXY" to noProxy)
        assertThat(ConfiguredProxy(env::get) { null }.appliesTo(URI(target))).isEqualTo(applies)
    }

    @Test
    fun `the JVM's proxy properties apply unless nonProxyHosts excludes the target`() {
        val properties = mapOf("https.proxyHost" to "proxy.test", "https.proxyPort" to "3128", "http.nonProxyHosts" to "*.inside.test")
        val before = properties.keys.associateWith(System::getProperty)
        properties.forEach(System::setProperty)
        try {
            val proxy = ConfiguredProxy(env = { null })
            assertThat(proxy.appliesTo(URI("https://git.example.test/"))).isTrue()
            assertThat(proxy.appliesTo(URI("https://git.inside.test/"))).isFalse()
        } finally {
            before.forEach { (name, value) -> if (value == null) System.clearProperty(name) else System.setProperty(name, value) }
        }
    }

    // A proxy for one port only, so tests running at the same time are not affected.
    private fun proxyFor(port: Int) =
        object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                listOf(
                    if (uri.port ==
                        port
                    ) {
                        Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 1))
                    } else {
                        Proxy.NO_PROXY
                    },
                )

            override fun connectFailed(
                uri: URI,
                address: SocketAddress,
                failure: IOException,
            ) = Unit
        }

    @Test
    fun `a checked client connects directly past a configured proxy and warns once, without the proxy's address`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") {
            it.sendResponseHeaders(204, -1)
            it.close()
        }
        server.start()
        val warnings = ConcurrentLinkedQueue<String>()
        val handler =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    if (record.level == Level.WARNING) warnings += record.message
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger(EolentHttpClients::class.java.name)
        logger.addHandler(handler)
        // A selector of the application's own: the JVM's default one never proxies loopback, where the test server is.
        val before = ProxySelector.getDefault()
        ProxySelector.setDefault(proxyFor(server.address.port))
        try {
            val policy = OutgoingAddressPolicy(listOf(ExemptAddress("127.0.0.1", server.address.port)), requireHttps = false)
            val client = EolentHttpClients(addresses = policy).client("partner") { checkAddresses = true }
            repeat(2) {
                val response =
                    client
                        .get()
                        .uri("http://127.0.0.1:${server.address.port}/")
                        .retrieve()
                        .toBodilessEntity()
                assertThat(response.statusCode.value()).isEqualTo(204)
            }
        } finally {
            ProxySelector.setDefault(before)
            logger.removeHandler(handler)
            server.stop(0)
        }
        assertThat(warnings).containsExactly(
            "outgoing client=partner checks addresses, so it connects directly and does not use the configured HTTP proxy",
        )
    }
}
