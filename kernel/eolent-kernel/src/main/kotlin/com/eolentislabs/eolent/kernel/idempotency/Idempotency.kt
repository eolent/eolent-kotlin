package com.eolentislabs.eolent.kernel.idempotency

import java.security.MessageDigest
import java.time.Duration

/**
 * The stored result of a request that carried an `Idempotency-Key`: what a repeated request gets back.
 *
 * Only a response for which [isStorable] is true can be built. The work of the request is already committed when its
 * response is known, so the caller checks [isStorable] first and, when it is false (an error, a body over the size limit,
 * or a header over the length limit), releases the key ([IdempotencyStore.release]) instead of storing: a repeated
 * request then runs again, and the client still gets the response of the work that succeeded.
 */
public class IdempotencyResponse(
    public val status: Int,
    public val contentType: String?,
    public val location: String?,
    public val etag: String?,
    body: ByteArray,
) {
    private val bytes = body.copyOf()

    /** A copy of the body. */
    public val body: ByteArray get() = bytes.copyOf()

    init {
        require(isStorable(status, contentType, location, etag, bytes.size)) {
            "Only a successful response within the limits is stored; check isStorable first and release the key otherwise."
        }
    }

    public companion object {
        private val SUCCESS = 200..299

        /**
         * True when a response can be stored: a success, a body of at most [IdempotencyLimits.MAX_STORED_BODY_BYTES]
         * bytes, and headers of at most [IdempotencyLimits.MAX_HEADER_LENGTH] characters.
         */
        public fun isStorable(
            status: Int,
            contentType: String?,
            location: String?,
            etag: String?,
            bodySize: Int,
        ): Boolean =
            status in SUCCESS &&
                bodySize <= IdempotencyLimits.MAX_STORED_BODY_BYTES &&
                listOfNotNull(contentType, location, etag).all { it.length <= IdempotencyLimits.MAX_HEADER_LENGTH }
    }
}

/** What is known about an idempotency key of a caller in a tenant. */
public class IdempotencyRecord(
    /** The hash of the request that first used the key ([IdempotencyKeys.requestHash]). */
    public val requestHash: String,
    /** The stored response; null while the first request has not finished, or died before it stored one. */
    public val response: IdempotencyResponse?,
)

/**
 * The store behind `Idempotency-Key` (hub `spec/api-conventions.md` section 7). A key belongs to a caller (the subject of
 * the token) in the current tenant. The claim on a key is saved in the same transaction as the work of the request, so
 * the work and the claim exist together or not at all; the response is stored when the request has finished. Calls
 * block; they run on virtual threads.
 */
public interface IdempotencyStore {
    /** The record of a key that has not expired, or null. */
    public fun find(
        subject: String,
        key: String,
    ): IdempotencyRecord?

    /**
     * Claims the key for the request with [requestHash]. The claim is saved by the next commit of the unit of work, with
     * the changes of the request; nothing is saved if the request does not commit. A store that sees at once that
     * another request holds the key (one without transactions) throws [IdempotencyConflictException] here instead, and
     * the request is answered from the other one.
     */
    public fun claim(
        subject: String,
        key: String,
        requestHash: String,
    )

    /**
     * As [claim], with the time the completed response is kept at least: [IdempotencyLimits.RESPONSE_LIFETIME] or
     * [retainFor], the longer. The incoming-webhook helper keeps the claims of senders' event ids 7 days this way. A store
     * that cannot keep a claim longer does not override this, and the call fails rather than keep it shorter.
     */
    public fun claim(
        subject: String,
        key: String,
        requestHash: String,
        retainFor: java.time.Duration,
    ): Unit = throw UnsupportedOperationException("This idempotency store cannot keep a claim for $retainFor.")

    /**
     * Stores the response of the request that claimed the key, so repeated requests get it. Returns false, and stores
     * nothing, when the key was not claimed: the request did not save its work with the unit of work, so it is not
     * protected.
     */
    public fun complete(
        subject: String,
        key: String,
        response: IdempotencyResponse,
    ): Boolean

    /**
     * Releases a key whose claim was committed but whose request did not end in a success, so a repeated request runs
     * again (errors are not stored). The committed work is not undone. Does nothing for a key this request did not claim.
     */
    public fun release(
        subject: String,
        key: String,
    )
}

/**
 * Thrown by the unit of work when the commit of a request that claimed a key lost the race against another request with
 * the same key: the work was not done, and the request is answered from the winner.
 */
public class IdempotencyConflictException(
    message: String = "Another request claimed the same idempotency key first.",
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Limits of idempotency keys. */
public object IdempotencyLimits {
    /** The longest key. */
    public const val MAX_KEY_LENGTH: Int = 255

    /** The largest response body that is stored; a larger response is not stored and the key is released. */
    public const val MAX_STORED_BODY_BYTES: Int = 256 * 1024

    /** The longest stored `Content-Type`, `Location` or `ETag`, so a stored response stays within a known size. */
    public const val MAX_HEADER_LENGTH: Int = 2048

    /** How long a claim lasts while its request has not finished. */
    public val CLAIM_LIFETIME: Duration = Duration.ofMinutes(5)

    /** How long a stored response is kept. */
    public val RESPONSE_LIFETIME: Duration = Duration.ofHours(24)
}

/** The rules of keys and the hash that tells "the same request" from "the same key with another request". */
public object IdempotencyKeys {
    /** A key is 1 to [IdempotencyLimits.MAX_KEY_LENGTH] visible ASCII characters (`0x21` to `0x7E`). */
    public fun isValidKey(key: String): Boolean = key.length in 1..IdempotencyLimits.MAX_KEY_LENGTH && key.all { it in '!'..'~' }

    /**
     * The SHA-256 of the method, path, query and body of a request, in lowercase hex. A repeated request with the same
     * key and the same hash returns the original result; the same key with another hash is refused with `422`.
     */
    public fun requestHash(
        method: String,
        path: String,
        query: String?,
        body: ByteArray,
    ): String = hashOf(listOf(method.uppercase().toByteArray(), path.toByteArray(), query.orEmpty().toByteArray(), body))

    /**
     * As the other [requestHash], for a request that confirms warnings with [confirmations], the values of
     * `Eolent-Confirm` (hub `spec/warnings.md` section 3): confirming makes another request. Without a value the hash is
     * the same as without the parameter.
     */
    public fun requestHash(
        method: String,
        path: String,
        query: String?,
        body: ByteArray,
        confirmations: List<String>,
    ): String =
        hashOf(
            listOf(method.uppercase().toByteArray(), path.toByteArray(), query.orEmpty().toByteArray(), body) +
                confirmations.map(String::toByteArray),
        )

    // Each part is prefixed with its length, so no two different requests give the same input.
    private fun hashOf(parts: List<ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            digest.update(part.size.toString().toByteArray())
            digest.update(':'.code.toByte())
            digest.update(part)
        }
        return digest.digest().toHexString()
    }
}
