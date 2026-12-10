package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.settings.Settings
import io.micrometer.observation.ObservationRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles

/** `eolent.outgoing-addresses.*`: the address check of outgoing calls whose address a tenant or an operator can set. */
@ConfigurationProperties("eolent.outgoing-addresses")
public data class OutgoingAddressProperties(
    /**
     * `host:port` pairs let through the check, for a test deployment only (the conformance suite's webhook receiver). A
     * production host does not start with one.
     */
    val exempt: List<String> = emptyList(),
    /** False allows `http` targets: development and tests. Outside them it stays true. */
    val requireHttps: Boolean = true,
    /**
     * What single clients may reach beyond public addresses, by the client's name (hub ADR 0025). The deployment's
     * operator fills it, never a setting or data of a request.
     */
    val clients: Map<String, OutgoingClientAddressProperties> = emptyMap(),
)

/** `eolent.outgoing-addresses.clients.<name>.*`. */
public data class OutgoingClientAddressProperties(
    /**
     * Private networks the client may reach, as CIDR ranges such as `10.20.0.0/16` or `fd00:1234::/48`, each wholly
     * inside RFC 1918, `fc00::/7` or `100.64.0.0/10`.
     */
    val allowedNetworks: List<String> = emptyList(),
)

/** The [EolentHttpClients] of the application, with its settings, its observations and the address check. */
@AutoConfiguration(afterName = ["com.eolentislabs.eolent.data.EolentSettingsAutoConfiguration"])
@EnableConfigurationProperties(OutgoingAddressProperties::class)
public class EolentHttpAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentOutgoingAddressPolicy(
        properties: OutgoingAddressProperties,
        environment: Environment,
    ): OutgoingAddressPolicy {
        val production = environment.acceptsProfiles(Profiles.of("production", "prod"))
        check(!production || (properties.exempt.isEmpty() && properties.requireHttps)) {
            "eolent.outgoing-addresses.exempt and require-https=false are for test deployments: a production host does not start with them."
        }
        val exempt =
            properties.exempt.map { pair ->
                val host = pair.substringBeforeLast(':')
                val port = pair.substringAfterLast(':').toIntOrNull()
                require(host.isNotBlank() && port != null && pair.contains(':')) { "An exempt address is host:port, not \"$pair\"." }
                ExemptAddress(host, port)
            }
        return OutgoingAddressPolicy(exempt, properties.requireHttps, properties.clients.mapValues { it.value.allowedNetworks })
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHttpClients(
        settings: ObjectProvider<Settings>,
        observations: ObjectProvider<ObservationRegistry>,
        addresses: OutgoingAddressPolicy,
    ): EolentHttpClients = EolentHttpClients(settings.ifAvailable, observations.getIfAvailable { ObservationRegistry.NOOP }, addresses)

    /** A host does not start with a list of private networks for a client that it has not. */
    @Bean
    public fun eolentOutgoingNetworksCheck(clients: EolentHttpClients): SmartInitializingSingleton =
        SmartInitializingSingleton { clients.checkListedClients() }
}
