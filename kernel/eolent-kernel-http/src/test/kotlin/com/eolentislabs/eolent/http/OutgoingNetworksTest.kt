package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/** The private networks an operator lists for a client (hub ADR 0025, spec/events.md section 9). */
class OutgoingNetworksTest {
    private fun addresses(answer: String) = answer.split(' ').map(InetAddress::getByName).toTypedArray()

    private fun listed(
        answer: String,
        vararg networks: String,
    ) = OutgoingAddressPolicy(
        clients = mapOf("partner" to networks.toList()),
        dns = { addresses(answer) },
    ).forClient("partner")

    @ParameterizedTest
    @CsvSource(
        "10.20.0.5, true",
        "::ffff:10.20.0.5, true",
        "fd00:1234::7, true",
        "100.100.1.1, true",
        "93.184.215.14, true",
        "10.21.0.5, false",
        "::ffff:10.21.0.5, false",
        "fd00:9999::7, false",
        "64:ff9b::a14:5, false",
        "127.0.0.1, false",
        "::ffff:127.0.0.1, false",
        "::1, false",
        "0.0.0.0, false",
        "169.254.169.254, false",
        "::ffff:169.254.169.254, false",
        "fe80::1, false",
        "224.0.0.1, false",
        "ff02::1, false",
        "100.100.100.200, false",
        "192.0.0.192, false",
        "fd00:ec2::254, false",
    )
    fun `a list allows its private networks and nothing below the floor`(
        address: String,
        allowed: Boolean,
    ) {
        // The shared range and fd00::/8 hold metadata addresses: listing them does not allow those.
        val policy = listed(address, "10.20.0.0/16", "fd00:1234::/48", "100.64.0.0/10", "fd00:ec2::/32")
        val check = assertThatCode { policy.check(URI("https://git.example.test/")) }
        if (allowed) check.doesNotThrowAnyException() else check.isInstanceOf(RefusedAddressException::class.java)
    }

    @Test
    fun `a list is one client's only, and does not allow http`() {
        val policy = OutgoingAddressPolicy(clients = mapOf("partner" to listOf("10.20.0.0/16")), dns = { addresses("10.20.0.5") })
        val target = URI("https://git.example.test/")
        assertThatCode { policy.forClient("partner").check(target) }.doesNotThrowAnyException()
        for (other in listOf(policy, policy.forClient("other"))) {
            assertThatThrownBy { other.check(target) }.hasMessageContaining("not a public address")
        }
        assertThatThrownBy { policy.forClient("partner").check(URI("http://git.example.test/")) }.hasMessageContaining("https")
        assertThatThrownBy { listed("10.30.0.1", "10.20.0.0/16").check(target) }.hasMessageContaining("client \"partner\"")
        assertThatThrownBy { listed("169.254.169.254", "10.20.0.0/16").check(target) }.hasMessageContaining("whatever")
    }

    @ParameterizedTest
    @CsvSource(
        "10.20.0.5 93.184.215.14, 10.20.0.5",
        "93.184.215.14 10.20.0.5, 93.184.215.14",
        "10.20.0.5 10.20.0.6, 10.20.0.5",
        "10.20.0.5 10.30.0.1, ",
        "93.184.215.14 10.30.0.1, ",
        "10.20.0.5 127.0.0.1, ",
        "93.184.215.14 169.254.169.254, ",
    )
    fun `an answer with several addresses passes as a whole and is pinned to the first`(
        answer: String,
        pinned: String?,
    ) {
        val resolver = listed(answer, "10.20.0.0/16").resolver
        if (pinned == null) {
            assertThatThrownBy { resolver.resolve("git.example.test") }.isInstanceOf(RefusedAddressException::class.java)
        } else {
            assertThat(resolver.resolve("git.example.test")).containsExactly(InetAddress.getByName(pinned))
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "169.254.0.0/16", "127.0.0.0/8", "0.0.0.0/0", "::/0", "fe80::/10", "8.8.8.0/24", "1.20.0.0/16", "10.0.0.0/7",
            "172.0.0.0/8", "::ffff:10.20.0.0/112", "fd00::/6", "10.20.0.5/16", "10.20.0.0", "10.20/16", "010.0.0.0/8",
            "10.0.0.0/33", "10.0.0.0/+8", "intranet", "intranet/8", "fd00::1%en0/128", "",
        ],
    )
    fun `an entry that is not allowed is refused by name`(entry: String) {
        assertThatThrownBy { OutgoingAddressPolicy(clients = mapOf("partner" to listOf("10.20.0.0/16", entry))) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("\"$entry\"")
    }

    @ParameterizedTest
    @CsvSource(
        "100.100.100.200, 100.64.0.0/10",
        "::ffff:100.100.100.200, 100.64.0.0/10",
        "100.100.100.200, 100.100.100.200/32",
        "fd00:ec2::254, fc00::/7",
        "fd00:ec2::254, fd00::/8",
        "169.254.169.254, 10.0.0.0/8",
        "192.0.0.192, 10.0.0.0/8",
    )
    fun `a cloud metadata address is refused at the request although a listed range holds it`(
        address: String,
        network: String,
    ) {
        // Alone, and beside a listed address in the same answer.
        for (answer in listOf(address, "10.20.0.5 $address")) {
            val policy = listed(answer, "10.20.0.0/16", network)
            assertThatThrownBy { policy.check(URI("https://metadata.example.test/")) }.hasMessageContaining("whatever")
            assertThatThrownBy { policy.resolver.resolve("metadata.example.test") }.isInstanceOf(RefusedAddressException::class.java)
        }
    }

    private val runner = ApplicationContextRunner().withConfiguration(AutoConfigurations.of(EolentHttpAutoConfiguration::class.java))

    private class Partner(
        clients: EolentHttpClients,
        name: String,
        checked: Boolean,
        networks: List<String>,
    ) {
        init {
            repeat(2) {
                clients.client(name) {
                    checkAddresses = checked
                    allowedNetworks = networks
                }
            }
        }
    }

    private fun ApplicationContextRunner.withClient(
        name: String = "partner-git",
        checked: Boolean = true,
        networks: List<String> = emptyList(),
    ): ApplicationContextRunner =
        withInitializer { context ->
            (context as GenericApplicationContext).registerBean(
                name,
                Partner::class.java,
                Supplier { Partner(context.getBean(EolentHttpClients::class.java), name, checked, networks) },
            )
        }

    // The messages of the failure and its causes.
    private fun failure(context: AssertableApplicationContext) =
        assertThat(generateSequence(context.startupFailure) { it.cause }.joinToString { it.message.orEmpty() })

    private val key = "eolent.outgoing-addresses.clients"

    @Test
    fun `a list of configuration and code is joined and logged once as a warning`() {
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
        runner
            .withPropertyValues("$key.partner-git.allowed-networks=10.20.0.0/16,10.20.0.0/16")
            .withClient(networks = listOf("10.20.0.0/16"))
            .run { context ->
                assertThat(context).hasNotFailed()
                val policy = context.getBean(OutgoingAddressPolicy::class.java)
                assertThatCode { policy.forClient("partner-git").check(URI("https://10.20.0.5/")) }.doesNotThrowAnyException()
                assertThatThrownBy { policy.check(URI("https://10.20.0.5/")) }.isInstanceOf(RefusedAddressException::class.java)
            }
        logger.removeHandler(handler)
        assertThat(warnings).containsExactly("Outgoing client partner-git may reach the private networks 10.20.0.0/16")
    }

    @Test
    fun `an environment variable names a client without its dashes`() {
        runner
            .withInitializer { context ->
                context.environment.propertySources.addFirst(
                    SystemEnvironmentPropertySource(
                        "test-${StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME}",
                        mapOf<String, Any>("EOLENT_OUTGOINGADDRESSES_CLIENTS_PARTNERGIT_ALLOWEDNETWORKS_0" to "10.20.0.0/16"),
                    ),
                )
            }.withClient()
            .run { context ->
                assertThat(context).hasNotFailed()
                val policy = context.getBean(OutgoingAddressPolicy::class.java).forClient("partner-git")
                assertThatCode { policy.check(URI("https://10.20.0.5/")) }.doesNotThrowAnyException()
            }
    }

    @Test
    fun `a host does not start with a list that is not allowed`() {
        runner
            .withPropertyValues("$key.partner-git.allowed-networks=169.254.0.0/16")
            .withClient()
            .run { failure(it).contains("\"169.254.0.0/16\"") }
        runner.withClient(networks = listOf("127.0.0.0/8")).run { failure(it).contains("\"127.0.0.0/8\"") }
        runner
            .withPropertyValues("$key.partner-gti.allowed-networks=10.20.0.0/16")
            .withClient()
            .run { failure(it).contains("\"partner-gti\"", "no client of that name") }
        runner
            .withPropertyValues("$key.partner-git.allowed-networks=10.20.0.0/16")
            .withClient(checked = false)
            .run { failure(it).contains("\"partner-git\"", "checkAddresses") }
        runner
            .withPropertyValues("$key.Webhooks.allowed-networks=10.20.0.0/16")
            .run { failure(it).contains("tenant data") }
        runner.withClient("webhooks", networks = listOf("10.20.0.0/16")).run { failure(it).contains("tenant data") }
        runner
            .withPropertyValues("$key.partnergit.allowed-networks=10.20.0.0/16")
            .withClient()
            .withClient("partnergit")
            .run { failure(it).contains("fits both clients") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["127.0.0.1", "10.30.0.1"])
    fun `a listed client's name that changes its answer cannot reach a refused address`(second: String) {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val calls = AtomicInteger()
        server.createContext("/") {
            calls.incrementAndGet()
            it.sendResponseHeaders(204, -1)
            it.close()
        }
        server.start()
        try {
            // The check sees the listed address; the connection's lookup answers a refused one.
            val lookups = AtomicInteger()
            val policy =
                OutgoingAddressPolicy(
                    requireHttps = false,
                    clients = mapOf("partner" to listOf("10.20.0.0/16")),
                    dns = { addresses(if (lookups.getAndIncrement() == 0) "10.20.0.5" else second) },
                )
            val client =
                EolentHttpClients(addresses = policy).client("partner") {
                    baseUrl = "http://rebind.example:${server.address.port}"
                    checkAddresses = true
                }
            assertThatThrownBy {
                client
                    .get()
                    .uri("/")
                    .retrieve()
                    .toBodilessEntity()
            }.isInstanceOf(OutgoingCallFailure::class.java)
                .hasMessage("The address of the service of the client \"partner\" is refused; the call was not sent.")
            assertThat(calls.get()).isEqualTo(0)
        } finally {
            server.stop(0)
        }
    }
}
