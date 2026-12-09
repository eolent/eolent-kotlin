package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.SystemDefaultDnsResolver
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/** A host and port that a test deployment exempts from the address check, for example the conformance webhook receiver. */
public data class ExemptAddress(
    val host: String,
    val port: Int,
)

/** An outgoing address that the check refused; the message names the host, never a credential. */
public class RefusedAddressException(
    message: String,
) : RuntimeException(message)

/**
 * The check of outgoing addresses that a tenant or an operator can set (hub ADR 0021 decision 5, `spec/events.md`
 * section 9): `https` outside development, no private, loopback, link-local, unspecified or otherwise internal address
 * (IPv4, IPv6, IPv4-mapped and NAT64 IPv6), the addresses that passed used for the connection ([resolver]), and the
 * [exempt] pairs of a test deployment let through.
 */
public class OutgoingAddressPolicy(
    exempt: Collection<ExemptAddress> = emptySet(),
    /** False only in development and tests: `http` is then allowed too. */
    public val requireHttps: Boolean = true,
    private val dns: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
) {
    private val exempt: Set<ExemptAddress> = exempt.map { it.copy(host = it.host.lowercase()) }.toSet()

    /**
     * Checks [uri] as a target: its scheme and every address its host resolves to. Throws [RefusedAddressException]
     * otherwise. Done where the address is set (a subscription is created) and, through [resolver], at every connection.
     */
    public fun check(uri: URI) {
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase() ?: refuse("The address has no host.")
        val plainAllowed = scheme == "http" && (!requireHttps || isExempt(uri))
        if (scheme != "https" && !plainAllowed) refuse("The address of $host must use https.")
        if (uri.userInfo != null) refuse("The address of $host must not carry a user name or password.")
        if (!isExempt(uri)) resolveChecked(host)
    }

    /** [check] as `400 Eolent.Validation` at [pointer], for an address a request sets. */
    public fun checkInput(
        text: String?,
        pointer: String,
    ): URI {
        val uri = text?.let { runCatching { URI(it) }.getOrNull() }?.takeIf { it.isAbsolute }
        try {
            if (uri == null) throw RefusedAddressException("not an absolute address")
            check(uri)
        } catch (_: RefusedAddressException) {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))
        }
        return uri
    }

    /**
     * The resolver of the connections of a checked client: it resolves a host once, refuses it when any address is not
     * public, and gives the connection exactly the addresses that passed, so a second, different DNS answer cannot redirect
     * it (DNS rebinding). The host name stays the connection's for TLS.
     */
    public val resolver: DnsResolver =
        object : DnsResolver {
            override fun resolve(host: String): Array<InetAddress> = if (isExemptHost(host)) dns(host) else resolveChecked(host.lowercase())

            override fun resolveCanonicalHostname(host: String): String = SystemDefaultDnsResolver.INSTANCE.resolveCanonicalHostname(host)
        }

    private fun resolveChecked(host: String): Array<InetAddress> {
        val addresses =
            try {
                dns(host.removePrefix("[").removeSuffix("]"))
            } catch (_: UnknownHostException) {
                emptyArray()
            }
        if (addresses.isEmpty()) refuse("The host $host does not resolve.")
        addresses
            .firstOrNull {
                !isPublic(
                    it,
                )
            }?.let { refuse("The host $host resolves to ${it.hostAddress}, which is not a public address.") }
        return addresses
    }

    private fun isExempt(uri: URI): Boolean {
        val port =
            if (uri.port != -1) {
                uri.port
            } else if (uri.scheme.equals("https", true)) {
                HTTPS
            } else {
                HTTP
            }
        return ExemptAddress(uri.host.lowercase(), port) in exempt
    }

    // The resolver sees the host only: an exempted host is exempted on any port at connection time (exemptions exist in
    // test deployments only, and a production profile refuses them).
    private fun isExemptHost(host: String): Boolean = exempt.any { it.host == host.lowercase() }

    public companion object {
        private const val HTTP = 80
        private const val HTTPS = 443

        /** Whether [address] is a public unicast address, not one of the ranges an outgoing call must never reach. */
        public fun isPublic(address: InetAddress): Boolean {
            val bytes = address.address
            // IPv4 inside IPv6 (mapped ::ffff:a.b.c.d, compatible ::a.b.c.d, NAT64 64:ff9b::/96): the IPv4 part decides.
            val embedded = if (bytes.size == V6 && EMBEDDING.any { it.contains(bytes) }) bytes.copyOfRange(V6 - V4, V6) else null
            if (embedded != null) return isPublic(InetAddress.getByAddress(embedded))
            return BLOCKED.none { it.contains(bytes) }
        }

        private fun refuse(message: String): Nothing = throw RefusedAddressException(message)

        private const val V4 = 4
        private const val V6 = 16

        // Unspecified, private, loopback, link-local, shared (CGNAT), documentation, benchmarking, multicast, reserved and
        // broadcast IPv4; unspecified, loopback, discard, unique local, link-local, documentation and multicast IPv6, and the
        // tunnels that carry an IPv4 address in an IPv6 one (6to4 2002::/16, Teredo 2001::/32), refused whole.
        private val BLOCKED =
            listOf(
                "0.0.0.0/8",
                "10.0.0.0/8",
                "100.64.0.0/10",
                "127.0.0.0/8",
                "169.254.0.0/16",
                "172.16.0.0/12",
                "192.0.0.0/24",
                "192.0.2.0/24",
                "192.168.0.0/16",
                "198.18.0.0/15",
                "198.51.100.0/24",
                "203.0.113.0/24",
                "224.0.0.0/3",
                "::/128",
                "::1/128",
                "100::/64",
                "fc00::/7",
                "fe80::/10",
                "2001:db8::/32",
                "2002::/16",
                "2001::/32",
                "ff00::/8",
            ).map(Block::of)

        private val EMBEDDING = listOf("::ffff:0:0/96", "::/96", "64:ff9b::/96").map(Block::of)
    }

    /** An address block, `<address>/<prefix length>`. */
    private class Block(
        private val network: ByteArray,
        private val prefix: Int,
    ) {
        fun contains(address: ByteArray): Boolean {
            if (address.size != network.size) return false
            val whole = prefix / BITS
            if (!address.copyOfRange(0, whole).contentEquals(network.copyOfRange(0, whole))) return false
            val rest = prefix % BITS
            if (rest == 0) return true
            val mask = (BYTE shl (BITS - rest)) and BYTE
            return (address[whole].toInt() and mask) == (network[whole].toInt() and mask)
        }

        companion object {
            private const val BITS = 8
            private const val BYTE = 0xff

            fun of(text: String): Block {
                val (address, prefix) = text.split('/')
                // ::ffff:0:0 is turned into an IPv4 address by getByName; the block needs its 16 bytes.
                val bytes =
                    if (address ==
                        "::ffff:0:0"
                    ) {
                        ByteArray(V6).also {
                            it[10] = -1
                            it[11] = -1
                        }
                    } else {
                        InetAddress.getByName(address).address
                    }
                return Block(bytes, prefix.toInt())
            }
        }
    }
}
