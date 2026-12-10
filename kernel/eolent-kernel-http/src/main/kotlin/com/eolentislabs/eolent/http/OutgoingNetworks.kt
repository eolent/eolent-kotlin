package com.eolentislabs.eolent.http

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** An address block, `<address>/<prefix length>`. */
internal class Block(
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

    fun contains(other: Block): Boolean = prefix <= other.prefix && contains(other.network)

    fun overlaps(other: Block): Boolean = contains(other) || other.contains(this)

    /** Whether no bit is set after the prefix, so the address is the one of a network. */
    fun isNetworkAddress(): Boolean = (prefix until network.size * BITS).none { network[it / BITS].toInt() and (HIGH shr (it % BITS)) != 0 }

    override fun equals(other: Any?): Boolean = other is Block && prefix == other.prefix && network.contentEquals(other.network)

    override fun hashCode(): Int = HASH * network.contentHashCode() + prefix

    override fun toString(): String = "${InetAddress.getByAddress(network).hostAddress}/$prefix"

    companion object {
        private const val BITS = 8
        private const val BYTE = 0xff
        private const val HIGH = 0x80
        private const val HASH = 31
        private const val V6 = 16
        private const val MARKER = 10

        fun of(text: String): Block {
            val (address, prefix) = text.split('/')
            // ::ffff:0:0 is turned into an IPv4 address by getByName; the block needs its 16 bytes.
            val bytes =
                if (address == "::ffff:0:0") {
                    ByteArray(V6).also {
                        it[MARKER] = -1
                        it[MARKER + 1] = -1
                    }
                } else {
                    InetAddress.getByName(address).address
                }
            return Block(bytes, prefix.toInt())
        }
    }
}

/** The lists of private networks that clients may reach (hub ADR 0025): the rules an entry must keep. */
internal object OutgoingNetworks {
    /** The delivery client of the webhooks module: its targets are tenant data, so it never gets a list. */
    private const val WEBHOOKS = "webhooks"

    // Refused whatever a list says; a list entry that overlaps one stops the host.
    private val floor =
        listOf(
            "0.0.0.0/8",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "224.0.0.0/4",
            "::/128",
            "::1/128",
            "fe80::/10",
            "ff00::/8",
        ).map(Block::of)

    // The cloud metadata addresses outside the floor above (inside the shared range, inside fc00::/7, and 192.0.0.192):
    // refused at every request, whatever a list says. A list entry that holds one is accepted.
    private val metadata = listOf("100.100.100.200/32", "fd00:ec2::254/128", "192.0.0.192/32").map(Block::of)

    // The only classes a list may name addresses of.
    private val privateClasses =
        listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "fc00::/7").map(Block::of)

    private val dottedQuad = Regex("""((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)""")
    private val ipv6Characters = Regex("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*")
    private val digits = Regex("""\d{1,3}""")

    /**
     * Whether the list named [key] is the one of the client [name]: the names without regard to case, or the name
     * without its dashes, which is all an environment variable can express.
     */
    fun names(
        key: String,
        name: String,
    ): Boolean = key.equals(name, ignoreCase = true) || key.equals(name.replace("-", ""), ignoreCase = true)

    /** The networks of the list of [client]; throws [IllegalStateException] naming an entry that is not allowed. */
    fun parse(
        client: String,
        entries: List<String>,
    ): List<Block> {
        check(entries.isEmpty() || !client.equals(WEBHOOKS, ignoreCase = true)) {
            "The client \"$client\" cannot have allowed-networks: webhook subscribers are tenant data and keep the strict " +
                "check of addresses."
        }
        return entries.map { parseEntry(client, it) }.distinct()
    }

    fun isRefusedAlways(address: InetAddress): Boolean = unmapped(address).let { bytes -> (floor + metadata).any { it.contains(bytes) } }

    /** The bytes an address is judged by: IPv4 for an IPv4-mapped IPv6 address. */
    fun unmapped(address: InetAddress): ByteArray = InetAddress.getByAddress(address.address).address

    private fun parseEntry(
        client: String,
        entry: String,
    ): Block {
        fun reason(why: String) = "allowed-networks of the client \"$client\" has the entry \"$entry\", which $why."
        val parts = entry.trim().split('/')
        val address = parts.takeIf { it.size == 2 && digits.matches(it[1]) }?.let { literal(it[0]) }
        val prefix = parts.getOrNull(1)?.toIntOrNull()
        check(address != null && prefix != null && prefix <= address.size * Byte.SIZE_BITS) {
            reason("is not a CIDR range such as 10.20.0.0/16 or fd00:1234::/48")
        }
        val block = Block(address, prefix)
        check(block.isNetworkAddress()) { reason("has bits set after its prefix, so it is not the address of a network") }
        check(floor.none { it.overlaps(block) }) {
            reason("overlaps loopback, link-local, unspecified or multicast addresses, which are always refused")
        }
        check(privateClasses.any { it.contains(block) }) {
            reason("is not wholly inside a private class (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 100.64.0.0/10, fc00::/7)")
        }
        return block
    }

    // The bytes of a plain IPv4 or IPv6 literal, never a name that would be looked up. An IPv4-mapped IPv6 literal is not
    // one: an IPv4 network is written as IPv4.
    private fun literal(text: String): ByteArray? =
        when {
            dottedQuad.matches(text) -> Inet4Address.ofLiteral(text).address
            ipv6Characters.matches(text) -> ipv6(text)
            else -> null
        }

    // A mapped literal is read as an IPv4 address, which is how it is told apart.
    private fun ipv6(text: String): ByteArray? =
        runCatching { Inet6Address.ofLiteral(text) }.getOrNull()?.takeIf { it is Inet6Address }?.address
}
