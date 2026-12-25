package com.eolentislabs.eolent.web.incoming

import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Where an incoming webhook's tenant comes from: never the body alone (hub `spec/events.md` section 10). */
public sealed interface IncomingTenant {
    /**
     * A path variable of the endpoint names the sender's registration, which [registrations] maps to its tenant; an
     * unknown one is answered like a failed verification, so a caller cannot tell registered segments from others.
     */
    public class ByRegistration(
        public val pathVariable: String,
        public val registrations: (String) -> UUID?,
    ) : IncomingTenant

    /** The endpoint belongs to one tenant: the module's bound tenant. */
    public class Bound(
        public val tenantId: UUID,
    ) : IncomingTenant
}

/** How the sender signs its requests. */
public sealed interface IncomingVerification {
    /** Standard Webhooks: `webhook-id`, `webhook-timestamp`, `webhook-signature` (`v1,<base64>`), secret `whsec_<base64>`. */
    public data object StandardWebhooks : IncomingVerification

    /**
     * An HMAC of the sender's own: [header] holds the signature of [algorithm] (`HmacSHA256`, `HmacSHA512`, `HmacSHA1`) in
     * [encoding], after an optional [prefix] (`sha256=`). The signed content is the raw body, or with [timestampHeader]
     * `<timestamp>.<body>` with the timestamp in Unix seconds checked against the tolerance.
     */
    public data class Hmac(
        val header: String,
        val algorithm: String = "HmacSHA256",
        val encoding: Encoding = Encoding.HEX,
        val prefix: String = "",
        val timestampHeader: String? = null,
    ) : IncomingVerification {
        public enum class Encoding { HEX, BASE64 }
    }

    /**
     * HTTP Basic credentials (hub ADR 0035 decision 4), for a sender that cannot sign a request but can send an
     * `Authorization: Basic` header: [user] and a password that is the secret setting of the endpoint, each compared in
     * constant time. The credential is read only from the `Authorization` header, never from the path or the query
     * string. It carries no timestamp, so replay protection is the claimed event id alone, and the endpoint must be served
     * over TLS only (the application's own proxy or redirect: the helper cannot see it).
     */
    public data class Basic(
        val user: String,
    ) : IncomingVerification {
        init {
            require(user.isNotEmpty() && ':' !in user) { "A Basic user is not empty and has no colon." }
        }

        // Never the user: it is a part of the credential.
        override fun toString(): String = "Basic"
    }
}

/** Where the sender's event id is, read only after the verification. */
public sealed interface IncomingEventId {
    /** `webhook-id` for Standard Webhooks, or another header. */
    public data class Header(
        val name: String = "webhook-id",
    ) : IncomingEventId

    /** A field of the JSON body, as a JSON pointer (`/id`). */
    public data class JsonField(
        val pointer: String,
    ) : IncomingEventId
}

/** A verified, claimed notification, as its handler gets it. */
public class IncomingWebhook(
    /** The endpoint's name, also in the audit actor's `x-component` (`incoming-webhook:<name>`). */
    public val endpoint: String,
    public val tenantId: UUID,
    public val eventId: String,
    /** The raw body, as it was signed. */
    body: ByteArray,
    /** The request's headers, by lowercase name. */
    public val headers: Map<String, String>,
) {
    private val bytes: ByteArray = body.copyOf()

    public val body: ByteArray get() = bytes.copyOf()

    public val text: String get() = String(bytes, Charsets.UTF_8)
}

/** What the handler answers: a `2xx`, kept with the claim and answered to a repeat. */
public class IncomingWebhookResponse(
    public val status: Int = DEFAULT_STATUS,
    public val json: String? = null,
) {
    init {
        require(status in SUCCESS) { "An incoming webhook's handler answers 2xx; a failure is thrown, so the sender retries." }
    }

    private companion object {
        const val DEFAULT_STATUS = 202
        val SUCCESS = 200..299
    }
}

/**
 * An endpoint that receives calls from an outside service (hub ADR 0021 decision 6, `spec/events.md` section 10),
 * registered as a bean. Before [handler] runs, the helper limits the body, takes the tenant from [tenant], verifies the
 * signature on the raw bytes with the secret setting [secretSetting] of that tenant, and claims the sender's event id;
 * the handler runs with the `system` actor naming the endpoint, in a unit of work that commits its changes and the claim
 * together. It answers quickly and leaves long work to a job or an event handler. The event id is claimed only when the
 * signature covers it: an [IncomingVerification.Hmac] endpoint reads it from the signed body ([IncomingEventId.JsonField]),
 * since a header id could be changed to replay a signed body.
 */
public class IncomingWebhookEndpoint(
    /** Names the endpoint in the claims, the logs and the audit actor. Letters, digits and hyphens. */
    public val name: String,
    /** A `POST` path outside `/api`, with `{variable}` segments, for example `/hooks/payments/{registration}`. */
    public val path: String,
    public val tenant: IncomingTenant,
    public val verification: IncomingVerification,
    /** A secret setting (scope `tenant`) that holds the sender's secret. */
    public val secretSetting: String,
    public val eventId: IncomingEventId = IncomingEventId.Header(),
    public val maxBodyBytes: Int = DEFAULT_MAX_BODY,
    public val tolerance: Duration = Duration.ofMinutes(DEFAULT_TOLERANCE_MINUTES),
    /** How long a sender's event id is remembered; at least as long as the sender retries. */
    public val retainEventIds: Duration = Duration.ofDays(DEFAULT_RETAIN_DAYS),
    public val handler: (IncomingWebhook, Outbox) -> IncomingWebhookResponse,
) {
    init {
        require(NAME.matches(name)) { "An incoming webhook's name is letters, digits and hyphens: \"$name\"." }
        require(
            path.startsWith("/") && !path.startsWith("/api/"),
        ) { "An incoming webhook's path starts with / and is not under /api: \"$path\"." }
        require(maxBodyBytes > 0) { "The body limit is positive." }
        require(verification !is IncomingVerification.Basic || eventId !is IncomingEventId.Header) {
            "A Basic credential signs nothing, so a header id could be changed to replay a body: the event id of \"$name\" is read " +
                "from the body (IncomingEventId.JsonField)."
        }
        require(verification !is IncomingVerification.Hmac || eventId !is IncomingEventId.Header) {
            "An HMAC scheme signs the body, not a header: the event id of \"$name\" is read from the body (IncomingEventId.JsonField)."
        }
        require(
            retainEventIds >= Duration.ofDays(DEFAULT_RETAIN_DAYS),
        ) { "Event ids are kept at least 7 days (spec/events.md section 10)." }
        if (tenant is IncomingTenant.ByRegistration) {
            require("{${tenant.pathVariable}}" in path) { "The path \"$path\" has no {${tenant.pathVariable}} segment." }
        }
    }

    internal val pattern: Regex =
        Regex(
            "^" +
                path.split('/').joinToString("/") {
                    if (it.startsWith("{") &&
                        it.endsWith("}")
                    ) {
                        "(?<${it.trim('{', '}')}>[^/]+)"
                    } else {
                        Regex.escape(it)
                    }
                } +
                "$",
        )

    public companion object {
        public const val DEFAULT_MAX_BODY: Int = 256 * 1024
        private const val DEFAULT_TOLERANCE_MINUTES = 5L
        private const val DEFAULT_RETAIN_DAYS = 7L
        private val NAME = Regex("[A-Za-z0-9-]{1,64}")
    }
}

/** The signature checks; constant-time comparisons, no value in a message. */
internal object Signatures {
    /** Whether [verification] holds for [body] with [secret] at [now]. */
    fun verify(
        verification: IncomingVerification,
        secret: String,
        headers: Map<String, String>,
        body: ByteArray,
        now: Instant,
        tolerance: Duration,
    ): Boolean =
        when (verification) {
            IncomingVerification.StandardWebhooks -> standardWebhooks(secret, headers, body, now, tolerance)
            is IncomingVerification.Hmac -> hmac(verification, secret, headers, body, now, tolerance)
            is IncomingVerification.Basic -> basic(verification.user, secret, headers)
        }

    // The user and the password are compared as hashes, in constant time, so neither their length nor a prefix shows.
    private fun basic(
        user: String,
        secret: String,
        headers: Map<String, String>,
    ): Boolean {
        val header = headers["authorization"]?.trim() ?: return false
        if (secret.isEmpty() || header.length <= BASIC.length ||
            !header.regionMatches(0, BASIC, 0, BASIC.length, ignoreCase = true)
        ) {
            return false
        }
        val decoded =
            runCatching { String(Base64.getDecoder().decode(header.substring(BASIC.length).trim()), Charsets.UTF_8) }.getOrNull()
                ?: return false
        val colon = decoded.indexOf(':')
        if (colon < 0) return false
        val userMatches = MessageDigest.isEqual(sha256(decoded.substring(0, colon)), sha256(user))
        val passwordMatches = MessageDigest.isEqual(sha256(decoded.substring(colon + 1)), sha256(secret))
        return userMatches && passwordMatches
    }

    private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    private const val BASIC = "Basic "

    private fun standardWebhooks(
        secret: String,
        headers: Map<String, String>,
        body: ByteArray,
        now: Instant,
        tolerance: Duration,
    ): Boolean {
        val id = headers["webhook-id"] ?: return false
        val timestamp = headers["webhook-timestamp"] ?: return false
        val signatures = headers["webhook-signature"] ?: return false
        if (!fresh(timestamp, now, tolerance)) return false
        val key = runCatching { Base64.getDecoder().decode(secret.removePrefix("whsec_")) }.getOrNull() ?: return false
        val expected = mac("HmacSHA256", key, "$id.$timestamp.".toByteArray() + body)
        return signatures.split(' ').mapNotNull { it.removePrefix("v1,").takeIf { s -> it.startsWith("v1,") } }.any { candidate ->
            runCatching { Base64.getDecoder().decode(candidate) }.getOrNull()?.let { MessageDigest.isEqual(it, expected) } == true
        }
    }

    private fun hmac(
        verification: IncomingVerification.Hmac,
        secret: String,
        headers: Map<String, String>,
        body: ByteArray,
        now: Instant,
        tolerance: Duration,
    ): Boolean {
        val given = headers[verification.header.lowercase()]?.removePrefix(verification.prefix) ?: return false
        val signed =
            when (val header = verification.timestampHeader) {
                null -> {
                    body
                }

                else -> {
                    val timestamp = headers[header.lowercase()] ?: return false
                    if (!fresh(timestamp, now, tolerance)) return false
                    "$timestamp.".toByteArray() + body
                }
            }
        val expected = mac(verification.algorithm, secret.toByteArray(Charsets.UTF_8), signed)
        val decoded =
            when (verification.encoding) {
                IncomingVerification.Hmac.Encoding.HEX -> runCatching { given.trim().hexToByteArray() }.getOrNull()
                IncomingVerification.Hmac.Encoding.BASE64 -> runCatching { Base64.getDecoder().decode(given.trim()) }.getOrNull()
            } ?: return false
        return MessageDigest.isEqual(decoded, expected)
    }

    private fun fresh(
        timestamp: String,
        now: Instant,
        tolerance: Duration,
    ): Boolean {
        val seconds = timestamp.toLongOrNull() ?: return false
        return Duration.between(Instant.ofEpochSecond(seconds), now).abs() <= tolerance
    }

    fun mac(
        algorithm: String,
        key: ByteArray,
        content: ByteArray,
    ): ByteArray = Mac.getInstance(algorithm).apply { init(SecretKeySpec(key, algorithm)) }.doFinal(content)
}
