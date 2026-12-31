package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The cursors of list operations: opaque, authenticated and encrypted (AES-GCM), valid for a limited time, and bound to
 * the tenant and to the order, filters and search of the request (hub `spec/api-conventions.md` section 5: cursors are
 * opaque and expire). The position inside is a list of strings that the module chose, for example the sort values and
 * the id of the last item of a page. All instances of an application share [key], so a cursor works on any of them.
 */
public class ListCursors(
    key: ByteArray,
    private val clock: Clock,
    private val lifetime: Duration = Duration.ofHours(1),
) {
    private val secret: SecretKey
    private val random = SecureRandom()
    private val mapper = JsonMapper.builder().build()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    init {
        require(key.size == KEY_BYTES) { "A cursor key has $KEY_BYTES bytes (AES-256)." }
        secret = SecretKeySpec(key.copyOf(), "AES")
    }

    private class Payload(
        val position: List<String>,
        val scope: String,
        val tenant: String?,
        val expires: Long,
    )

    /**
     * The cursor of the page that starts after [position], for a request of [scope] in [tenant].
     *
     * @throws ValidationException `400 Eolent.Validation` with an `Eolent.Validation.Invalid` item for `sort`: the values
     *   of the position are too long for a cursor, so a list cannot be paged in this order past this record.
     */
    public fun encode(
        position: List<String>,
        request: ListRequest,
        tenant: UUID?,
    ): String {
        val payload = Payload(position, digest(request), tenant?.toString(), (clock.instant() + lifetime).epochSecond)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, nonce)) }
        val json = mapper.createObjectNode()
        json.putArray("p").apply { payload.position.forEach(::add) }
        json.put("s", payload.scope)
        payload.tenant?.let { json.put("t", it) }
        json.put("e", payload.expires)
        val cursor = encoder.encodeToString(nonce + cipher.doFinal(mapper.writeValueAsBytes(json)))
        // Refused here rather than when it comes back: a page never hands out a cursor its next request would reject.
        if (cursor.length > MAX_LENGTH) throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("sort"))
        return cursor
    }

    /**
     * The position in [cursor], checked against the [request] and [tenant] it is used with.
     *
     * @throws ValidationException `400 Eolent.Validation` with an `Eolent.Validation.Invalid` item for `cursor`: it was
     *   changed, has expired, or belongs to another order, filter, search or tenant.
     */
    public fun decode(
        cursor: String,
        request: ListRequest,
        tenant: UUID?,
    ): List<String> {
        val payload = read(cursor)
        val valid =
            payload != null &&
                payload.expires >= clock.instant().epochSecond &&
                payload.scope == digest(request) &&
                payload.tenant == tenant?.toString()
        if (!valid) throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
        return payload.position
    }

    // The cursor holds a digest of the scope, not the scope: a long search or many filter values do not make it long.
    private fun digest(request: ListRequest): String =
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(request.cursorScope.toByteArray()))

    private fun read(cursor: String): Payload? =
        try {
            val bytes = decoder.decode(cursor)
            if (bytes.size <= NONCE_BYTES) return null
            val cipher =
                Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, bytes, 0, NONCE_BYTES))
                }
            val json = mapper.readTree(cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES))
            val position =
                json
                    .get("p")
                    ?.takeIf { node -> node.isArray && node.values().all { it.isString } }
                    ?.values()
                    ?.map { it.stringValue() }
            val scope = json.get("s")?.stringValue()
            val expires = json.get("e")?.takeIf { it.isNumber }?.longValue()
            if (position == null || scope == null ||
                expires == null
            ) {
                null
            } else {
                Payload(position, scope, json.get("t")?.stringValue(), expires)
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: JacksonException) {
            null
        }

    public companion object {
        public const val KEY_BYTES: Int = 32

        /** The longest cursor that is written or read. */
        public const val MAX_LENGTH: Int = 4096
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        /** A new random key, for an application that runs one instance and accepts that cursors end with a restart. */
        public fun randomKey(): ByteArray = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
    }
}
