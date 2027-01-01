package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.Confirmations
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyKeys
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.Problem
import com.eolentislabs.eolent.web.ProblemWriter
import com.eolentislabs.eolent.web.security.EolentRequestFilter
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingResponseWrapper
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.time.Duration

/**
 * `Idempotency-Key` for operations marked `@EolentOperation(idempotent = true)` (hub `spec/api-conventions.md` section
 * 7): a repeated request with the same key and the same request gets the original response, the same key with another
 * request is `422 Eolent.IdempotencyKeyReuse`. It runs after the checks of the request, inside its tenant and caller, so
 * a caller who may not use the operation never reaches the store. A key belongs to the caller in the tenant.
 *
 * The claim on the key is saved with the work of the request (the store joins the unit of work), so the work and the
 * claim exist together or not at all. Only a success is stored; after an error the key is released, so a repeated
 * request runs again.
 *
 * When a success cannot be stored, the client still gets it, but the key protects the work only until its claim
 * expires ([com.eolentislabs.eolent.kernel.idempotency.IdempotencyLimits.CLAIM_LIFETIME]); a repeat after that runs again.
 *
 * A request that loses the race for its key gets [com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException]
 * from the unit of work, and this filter answers it from the winner. An application's own `@ExceptionHandler` runs
 * before that: one that handles `Exception` broadly must let this exception through (rethrow it).
 */
public class IdempotencyFilter(
    /** The store, looked up when a request needs it; none means no operation is idempotent (checked at startup). */
    private val stores: () -> IdempotencyStore?,
    private val writer: ProblemWriter,
    private val waitLimit: Duration = DEFAULT_WAIT,
) : OncePerRequestFilter() {
    private val log: System.Logger = System.getLogger(IdempotencyFilter::class.java.name)
    private val mapper: JsonMapper = JsonMapper.builder().build()

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val operation = EolentRequestFilter.operationOf(request)
        val keys = request.getHeaders(HEADER)?.toList().orEmpty()
        val store = stores()
        if (operation?.idempotent != true || keys.isEmpty() || store == null) return chain.doFilter(request, response)
        if (!operation.dryRunUnkeyed) return keyed(store, request, response, chain, keys, null)
        // A request that only checks (an import with dryRun) has no side effect: its key is not looked at. The body says
        // so, and is read first; what is not JSON claims nothing either, the handler refuses it.
        val body = request.inputStream.readNBytes(ImportEndpoints.MAX_BODY_BYTES + 1)
        if (body.size > ImportEndpoints.MAX_BODY_BYTES) return tooLarge(request, response)
        val parsed =
            try {
                mapper.readTree(body)
            } catch (
                @Suppress("SwallowedException") malformed: JacksonException,
            ) {
                null
            }
        val dryRun = parsed?.let { ImportEndpoints.property(it, "dryRun") }
        if (parsed == null || (dryRun?.isBoolean == true && dryRun.booleanValue())) {
            return chain.doFilter(Buffered(request, body), response)
        }
        keyed(store, request, response, chain, keys, body)
    }

    private fun tooLarge(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = writer.write(request, response, Problem(PlatformErrors.PAYLOAD_TOO_LARGE))

    // [read] is the body when it was already read.
    private fun keyed(
        store: IdempotencyStore,
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
        keys: List<String>,
        read: ByteArray?,
    ) {
        // A header that is present but empty or repeated is a client mistake, not "no key": the protection it asked for is
        // not silently dropped.
        val key = keys.singleOrNull()?.takeIf(IdempotencyKeys::isValidKey)
        val caller = TenantContext.currentCaller
        // The startup check makes sure an idempotent operation always has a caller; a key without one is refused.
        if (key == null || caller == null) {
            return writer.write(
                request,
                response,
                Problem.validation(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(HEADER))),
            )
        }
        // A key belongs to the caller in the tenant: a host principal that switches tenants has a set of keys in each.
        val subject = "${caller.id}@${TenantContext.currentTenantId ?: "host"}"
        // Read at most one byte more than the limit, so a larger body is refused without buffering it whole.
        val body = read ?: request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (read == null && body.size > MAX_BODY_BYTES) return tooLarge(request, response)
        val confirmations = request.getHeaders(Confirmations.HEADER)?.toList().orEmpty()
        val hash = IdempotencyKeys.requestHash(request.method, request.requestURI, request.queryString, body, confirmations)
        val existing = store.find(subject, key)
        if (existing != null) return replay(store, request, response, subject, key, hash, existing)
        // A store without transactions sees the race at the claim: answered from the winner, like a lost commit.
        if (!claim(store, subject, key, hash)) return fromWinner(store, request, response, subject, key, hash)
        val captured = ContentCachingResponseWrapper(response)
        try {
            chain.doFilter(Buffered(request, body), captured)
        } catch (
            @Suppress("TooGenericExceptionCaught") exception: Exception,
        ) {
            if (generateSequence<Throwable>(exception) { it.cause }.any { it is IdempotencyConflictException }) {
                // Another request with the same key committed first, and this one saved nothing and holds no claim: it is
                // answered from the winner, and nothing is released.
                captured.resetBuffer()
                return fromWinner(store, request, response, subject, key, hash)
            }
            // Any other failure: the claim of a request that did not succeed is released, and the failure goes on unchanged;
            // a failure of the release is kept with it, never in its place.
            try {
                store.release(subject, key)
            } catch (
                @Suppress("TooGenericExceptionCaught") releaseFailure: RuntimeException,
            ) {
                exception.addSuppressed(releaseFailure)
            }
            throw exception
        }
        try {
            complete(store, subject, key, captured)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            // The work is committed and its response is known: failing to store it must not turn the success into an
            // error. The claim stays unanswered: a repeat within the wait gets 503, and once the claim expires
            // (IdempotencyLimits.CLAIM_LIFETIME) the key no longer protects the work, and a repeat runs it again.
            log.log(System.Logger.Level.WARNING, "The response of an idempotent request could not be stored", failure)
        }
        captured.copyBodyToResponse()
    }

    private fun complete(
        store: IdempotencyStore,
        subject: String,
        key: String,
        captured: ContentCachingResponseWrapper,
    ) {
        val body = captured.contentAsByteArray
        val location = captured.getHeader("Location")
        val etag = captured.getHeader("ETag")
        if (!IdempotencyResponse.isStorable(captured.status, captured.contentType, location, etag, body.size)) {
            // An error, or a response over the limits: not stored, and a repeated request runs again.
            store.release(subject, key)
            return
        }
        val stored = store.complete(subject, key, IdempotencyResponse(captured.status, captured.contentType, location, etag, body))
        if (!stored) {
            log.log(
                System.Logger.Level.WARNING,
                "An idempotent operation succeeded without saving its work with the unit of work; its key does not protect it",
            )
        }
    }

    private fun fromWinner(
        store: IdempotencyStore,
        request: HttpServletRequest,
        response: HttpServletResponse,
        subject: String,
        key: String,
        hash: String,
    ) {
        val winner = store.find(subject, key) ?: return unavailable(request, response)
        replay(store, request, response, subject, key, hash, winner)
    }

    // False when the store refuses the claim because another request holds the key.
    private fun claim(
        store: IdempotencyStore,
        subject: String,
        key: String,
        hash: String,
    ): Boolean =
        try {
            store.claim(subject, key, hash)
            true
        } catch (exception: IdempotencyConflictException) {
            log.log(System.Logger.Level.DEBUG, "Idempotency key claimed by a concurrent request", exception)
            false
        }

    private fun replay(
        store: IdempotencyStore,
        request: HttpServletRequest,
        response: HttpServletResponse,
        subject: String,
        key: String,
        hash: String,
        found: IdempotencyRecord,
    ) {
        var record: IdempotencyRecord = found
        val deadline = System.nanoTime() + waitLimit.toNanos()
        while (true) {
            if (record.requestHash != hash) return writer.write(request, response, Problem(PlatformErrors.IDEMPOTENCY_KEY_REUSE))
            val stored = record.response
            if (stored != null) return write(response, stored)
            // The first request has claimed the key and not finished: give it a moment, then ask the client to come back.
            if (System.nanoTime() >= deadline) return unavailable(request, response)
            Thread.sleep(POLL.toMillis())
            record = store.find(subject, key) ?: return unavailable(request, response)
        }
    }

    private fun write(
        response: HttpServletResponse,
        stored: IdempotencyResponse,
    ) {
        response.status = stored.status
        stored.contentType?.let { response.contentType = it }
        // Set or removed: a request that lost the race may have set its own before it failed.
        response.setHeader("Location", stored.location)
        response.setHeader("ETag", stored.etag)
        response.outputStream.write(stored.body)
    }

    private fun unavailable(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        response.setHeader("Retry-After", "1")
        writer.write(request, response, Problem(PlatformErrors.UNAVAILABLE))
    }

    /** The request with its body read once, so it can be both hashed and handled. */
    private class Buffered(
        request: HttpServletRequest,
        private val body: ByteArray,
    ) : HttpServletRequestWrapper(request) {
        override fun getInputStream(): ServletInputStream {
            val input = ByteArrayInputStream(body)
            return object : ServletInputStream() {
                override fun read(): Int = input.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int = input.read(b, off, len)

                override fun isFinished(): Boolean = input.available() == 0

                override fun isReady(): Boolean = true

                override fun setReadListener(listener: ReadListener?): Unit = throw UnsupportedOperationException()
            }
        }

        override fun getReader(): BufferedReader = BufferedReader(InputStreamReader(inputStream, characterEncoding ?: "UTF-8"))
    }

    public companion object {
        public const val HEADER: String = "Idempotency-Key"

        /** The largest request body of an idempotent request; it is hashed in memory. */
        public const val MAX_BODY_BYTES: Int = 1024 * 1024

        private val POLL: Duration = Duration.ofMillis(200)
        private val DEFAULT_WAIT: Duration = Duration.ofSeconds(10)
    }
}
