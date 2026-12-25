package com.eolentislabs.eolent.kernel.links

import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.kernel.secrets.SecretUnreadableException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** What [RecordLinkSigner.verify] found. */
public enum class RecordLinkStatus {
    /** Genuine, for this purpose, and not yet expired. */
    VALID,

    /** Genuine and for this purpose, but past its expiry: the caller may offer a fresh link to the address the record holds. */
    EXPIRED,

    /** Not readable: damaged, made with a gone key or for another purpose, or no link at all. Nothing in it can be trusted. */
    INVALID,
}

/**
 * The result of checking a link token. [tenantId], [recordId] and [expiresAt] are set only when [status] is
 * [RecordLinkStatus.VALID] or [RecordLinkStatus.EXPIRED]. [toString] names nothing of the link.
 */
public class RecordLink private constructor(
    public val status: RecordLinkStatus,
    public val tenantId: UUID?,
    public val recordId: UUID?,
    public val expiresAt: Instant?,
) {
    override fun toString(): String = "RecordLink($status)"

    public companion object {
        /** The result for a token that cannot be read. */
        public val INVALID: RecordLink = RecordLink(RecordLinkStatus.INVALID, null, null, null)

        /** The result for a genuine token. */
        public fun of(
            status: RecordLinkStatus,
            tenantId: UUID,
            recordId: UUID,
            expiresAt: Instant,
        ): RecordLink {
            require(status != RecordLinkStatus.INVALID) { "An invalid link names nothing: use INVALID." }
            return RecordLink(status, tenantId, recordId, expiresAt)
        }
    }
}

/**
 * Signs and checks a link that opens **one record of one tenant** for a limited time, without a password or an
 * account (the portal link of a helpdesk ticket, a shared file, a one-time confirmation). The token names the tenant,
 * the record and the expiry and nothing else: no name, no address, no other personal data, so it is safe to put in an
 * address. It is encrypted and authenticated with the deployment's key ring (`eolent.secrets.*`), so it cannot be
 * changed or made up, and it is valid for one **purpose** only: a token made for `helpdesk.ticket` never opens anything
 * for another purpose. A token is not an authorisation by itself: the caller still decides what the holder may do with
 * the record and must give back nothing else of the tenant. Links made before a restart open after it only while the
 * key ring is kept. No member puts a token into an exception message.
 */
public interface RecordLinkSigner {
    /**
     * A signed token that opens [recordId] of [tenantId] for [lifetime].
     *
     * @param purpose what the link is for, such as `helpdesk.ticket`: the module and the kind of record.
     * @param lifetime more than zero and at most [MAXIMUM_LIFETIME].
     * @return URL-safe text.
     */
    public fun sign(
        purpose: String,
        tenantId: UUID,
        recordId: UUID,
        lifetime: Duration,
    ): String

    /** Checks [token] for [purpose]. It never throws for a bad token: one that cannot be read is [RecordLinkStatus.INVALID]. */
    public fun verify(
        purpose: String,
        token: String,
    ): RecordLink

    public companion object {
        /** The longest lifetime a link may have, 366 days. */
        public val MAXIMUM_LIFETIME: Duration = Duration.ofDays(366)
    }
}

/** The [RecordLinkSigner] over the deployment's [SecretProtector], one purpose per link purpose, apart from the secrets' purposes. */
public class SecretRecordLinkSigner(
    private val protector: SecretProtector,
    private val clock: Clock = Clock.systemUTC(),
) : RecordLinkSigner {
    override fun sign(
        purpose: String,
        tenantId: UUID,
        recordId: UUID,
        lifetime: Duration,
    ): String {
        require(purpose.isNotBlank()) { "A link has a purpose." }
        require(tenantId != NIL && recordId != NIL) { "A link names a tenant and a record." }
        require(!lifetime.isZero && !lifetime.isNegative && lifetime <= RecordLinkSigner.MAXIMUM_LIFETIME) {
            "A link lives for more than zero and at most 366 days."
        }
        val expires = clock.instant().plus(lifetime).epochSecond
        val payload = "${compact(tenantId)}.${compact(recordId)}.$expires"
        return ENCODER.encodeToString(protector.protect(purposeOf(purpose), payload).toByteArray(Charsets.UTF_8))
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override fun verify(
        purpose: String,
        token: String,
    ): RecordLink {
        require(purpose.isNotBlank()) { "A link has a purpose." }
        if (token.isEmpty()) return RecordLink.INVALID
        // Nothing about the token leaves this method, not even the message of an exception.
        val parts =
            try {
                protector.unprotect(purposeOf(purpose), String(DECODER.decode(token), Charsets.UTF_8)).split('.')
            } catch (_: SecretUnreadableException) {
                return RecordLink.INVALID
            } catch (_: IllegalArgumentException) {
                return RecordLink.INVALID
            }
        val tenant = parts.getOrNull(0)?.let(::uuidOf)
        val record = parts.getOrNull(1)?.let(::uuidOf)
        val seconds = parts.getOrNull(2)?.takeIf { text -> text.isNotEmpty() && text.all { it in '0'..'9' } }?.toLongOrNull()
        val expires = seconds?.let { runCatching { Instant.ofEpochSecond(it) }.getOrNull() }
        if (parts.size != PARTS || tenant == null || record == null) return RecordLink.INVALID
        if (expires == null) return RecordLink.INVALID
        val status = if (clock.instant().isBefore(expires)) RecordLinkStatus.VALID else RecordLinkStatus.EXPIRED
        return RecordLink.of(status, tenant, record, expires)
    }

    private fun purposeOf(purpose: String): String = "Eolent.RecordLinks.v1/$purpose"

    private fun compact(id: UUID): String = id.toString().replace("-", "")

    private fun uuidOf(text: String): UUID? =
        text
            .takeIf { it.length == COMPACT_LENGTH && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?.let { UUID.fromString(it.replaceFirst(COMPACT_GROUPS, "$1-$2-$3-$4-$5")) }

    private companion object {
        val NIL: UUID = UUID(0, 0)
        val ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        val DECODER: Base64.Decoder = Base64.getUrlDecoder()
        val COMPACT_GROUPS = Regex("(.{8})(.{4})(.{4})(.{4})(.{12})")
        const val PARTS = 3
        const val COMPACT_LENGTH = 32
    }
}

/** The signer of a deployment with no key ring: nothing can be signed, and no token is valid. */
public class UnavailableRecordLinkSigner : RecordLinkSigner {
    override fun sign(
        purpose: String,
        tenantId: UUID,
        recordId: UUID,
        lifetime: Duration,
    ): String = error("Record links need a key ring: set eolent.secrets.keys and eolent.secrets.current-key-id.")

    override fun verify(
        purpose: String,
        token: String,
    ): RecordLink = RecordLink.INVALID
}
