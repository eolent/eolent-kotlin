package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.settings.Settings
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.core.IntervalFunction
import io.micrometer.common.KeyValue
import io.micrometer.observation.ObservationRegistry
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.core5.util.Timeout
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.http.client.observation.ClientRequestObservationContext
import org.springframework.http.client.observation.DefaultClientRequestObservationConvention
import org.springframework.web.client.RestClient
import org.springframework.web.util.DefaultUriBuilderFactory
import org.springframework.web.util.UriBuilder
import org.springframework.web.util.UriBuilderFactory
import java.net.URI
import java.time.Duration

/** How a client calls one outside service (the convention of `docs/integrations.md`). */
public class OutgoingCallOptions {
    /** A fixed base address; or read it from [baseAddressSetting]. */
    public var baseUrl: String? = null

    /** A setting holding the base address, read at every call, so a test or a staging deployment changes it without code. */
    public var baseAddressSetting: String? = null

    public var connectTimeout: Duration = Duration.ofSeconds(DEFAULT_CONNECT_SECONDS)

    /**
     * The longest wait for the service within one attempt: to connect a pooled connection, for the answer, and between two
     * reads of it. It is an inactivity limit, not a deadline: a service that keeps sending slowly keeps its attempt open.
     */
    public var attemptTimeout: Duration = Duration.ofSeconds(DEFAULT_ATTEMPT_SECONDS)

    /** All attempts of one call together: no retry starts that could end after it (it is checked between attempts). */
    public var totalTimeout: Duration = Duration.ofSeconds(DEFAULT_TOTAL_SECONDS)

    /** Attempts of a call that may be repeated (safe methods, or one marked [OutgoingCalls.RETRYABLE]); 1 for any other. */
    public var maxAttempts: Int = DEFAULT_ATTEMPTS

    /** The first wait before a retry; it doubles, with jitter. */
    public var retryBackoff: Duration = Duration.ofMillis(DEFAULT_BACKOFF_MILLIS)

    /** The circuit opens when this share of the recent calls failed (percent), after [circuitMinimumCalls] calls. */
    public var circuitFailureRate: Float = DEFAULT_FAILURE_RATE

    public var circuitMinimumCalls: Int = DEFAULT_MINIMUM_CALLS

    /** How long an open circuit refuses calls before it lets one through again. */
    public var circuitOpenFor: Duration = Duration.ofSeconds(DEFAULT_OPEN_SECONDS)

    /**
     * False for a client that calls many receivers of different owners (webhook deliveries): one circuit for all of them
     * would let one failing receiver stop the others. Each owner's failures are then handled by the caller.
     */
    public var circuitBreaker: Boolean = true

    /** For an address a tenant or an operator can set: the [OutgoingAddressPolicy] checks and pins it. */
    public var checkAddresses: Boolean = false

    private companion object {
        const val DEFAULT_CONNECT_SECONDS = 5L
        const val DEFAULT_ATTEMPT_SECONDS = 10L
        const val DEFAULT_TOTAL_SECONDS = 30L
        const val DEFAULT_ATTEMPTS = 3
        const val DEFAULT_BACKOFF_MILLIS = 200L
        const val DEFAULT_FAILURE_RATE = 50f
        const val DEFAULT_MINIMUM_CALLS = 10
        const val DEFAULT_OPEN_SECONDS = 30L
    }
}

/** Request attributes of the outgoing-call convention. */
public object OutgoingCalls {
    /**
     * Marks a request that may be repeated although its method is not safe, because it carries the outside service's
     * idempotency key: `client.post().attribute(OutgoingCalls.RETRYABLE, true)`. A plain `POST` is never repeated.
     */
    public const val RETRYABLE: String = "eolent.retryable"
}

/**
 * Makes the [RestClient] of one outside service with the convention's defaults (`docs/integrations.md`): timeouts per
 * attempt and in total, retries only for calls that are safe to repeat, a circuit breaker per client, a span and one log
 * line per call (client, method, path without the query, status, duration, attempt: never a body or a header), redirects
 * never followed, and for [OutgoingCallOptions.checkAddresses] the address check. A call that cannot be answered (a
 * timeout, a connection failure, a `5xx` after the retries, an open circuit) throws `503 Eolent.Unavailable`; the outside
 * service's body is never passed on.
 */
public class EolentHttpClients(
    private val settings: Settings? = null,
    private val observations: ObservationRegistry = ObservationRegistry.NOOP,
    private val addresses: OutgoingAddressPolicy = OutgoingAddressPolicy(),
) {
    /** The client named [name] (it names it in logs, spans and its circuit). */
    public fun client(
        name: String,
        configure: OutgoingCallOptions.() -> Unit = {},
    ): RestClient {
        val options = OutgoingCallOptions().apply(configure)
        require(
            options.baseUrl == null || options.baseAddressSetting == null,
        ) { "Give the client $name a base address or a setting, not both." }
        require(options.maxAttempts >= 1) { "A call has at least one attempt." }
        val breaker =
            CircuitBreaker.of(
                name,
                CircuitBreakerConfig
                    .custom()
                    .failureRateThreshold(options.circuitFailureRate)
                    .minimumNumberOfCalls(options.circuitMinimumCalls)
                    .slidingWindowSize(maxOf(options.circuitMinimumCalls, WINDOW))
                    .waitDurationInOpenState(options.circuitOpenFor)
                    .build(),
            )
        val builder =
            RestClient
                .builder()
                .requestFactory(requestFactory(options))
                .observationRegistry(observations)
                .observationConvention(WithoutQuery)
                .requestInterceptor(Resilience(name, options, breaker, addresses))
        when {
            options.baseAddressSetting != null -> {
                builder.uriBuilderFactory(
                    SettingBase(checkNotNull(settings), checkNotNull(options.baseAddressSetting)),
                )
            }

            options.baseUrl != null -> {
                builder.baseUrl(checkNotNull(options.baseUrl))
            }
        }
        return builder.build()
    }

    private fun requestFactory(options: OutgoingCallOptions): HttpComponentsClientHttpRequestFactory {
        val connections =
            PoolingHttpClientConnectionManagerBuilder
                .create()
                .setDefaultConnectionConfig(
                    ConnectionConfig
                        .custom()
                        .setConnectTimeout(Timeout.of(options.connectTimeout))
                        .setSocketTimeout(Timeout.of(options.attemptTimeout))
                        .build(),
                )
        if (options.checkAddresses) connections.setDnsResolver(addresses.resolver)
        val client =
            HttpClients
                .custom()
                .setConnectionManager(connections.build())
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.of(options.attemptTimeout)).build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .build()
        return HttpComponentsClientHttpRequestFactory(client)
    }

    // The base address from a setting, read for every request.
    private class SettingBase(
        private val settings: Settings,
        private val setting: String,
    ) : UriBuilderFactory {
        private fun current() = DefaultUriBuilderFactory(settings.string(setting))

        override fun expand(
            uriTemplate: String,
            uriVariables: Map<String, *>,
        ): URI = current().expand(uriTemplate, uriVariables)

        override fun expand(
            uriTemplate: String,
            vararg uriVariables: Any?,
        ): URI = current().expand(uriTemplate, *uriVariables)

        override fun uriString(uriTemplate: String): UriBuilder = current().uriString(uriTemplate)

        override fun builder(): UriBuilder = current().builder()
    }

    private class Resilience(
        private val name: String,
        private val options: OutgoingCallOptions,
        private val breaker: CircuitBreaker,
        private val addresses: OutgoingAddressPolicy,
    ) : ClientHttpRequestInterceptor {
        private val logger = System.getLogger(EolentHttpClients::class.java.name)
        private val backoff = IntervalFunction.ofExponentialRandomBackoff(options.retryBackoff, 2.0, RANDOMIZATION)

        override fun intercept(
            request: HttpRequest,
            body: ByteArray,
            execution: ClientHttpRequestExecution,
        ): ClientHttpResponse {
            if (options.checkAddresses) checkAddress(request)
            val retryable = request.method in SAFE || request.attributes[OutgoingCalls.RETRYABLE] == true
            val attempts = if (retryable) options.maxAttempts else 1
            val started = System.nanoTime()
            var attempt = 1
            while (true) {
                if (options.circuitBreaker && !breaker.tryAcquirePermission()) {
                    log(request, "circuit open", 0, attempt)
                    refuse("The circuit of $name is open after repeated failures.")
                }
                val t0 = System.nanoTime()
                val failure: String =
                    try {
                        val response = execution.execute(request, body)
                        val status = response.statusCode.value()
                        val took = System.nanoTime() - t0
                        if (status < SERVER_ERROR) {
                            if (options.circuitBreaker) breaker.onSuccess(took, java.util.concurrent.TimeUnit.NANOSECONDS)
                            log(request, status.toString(), took, attempt)
                            return response
                        }
                        response.close()
                        if (options.circuitBreaker) breaker.onError(took, java.util.concurrent.TimeUnit.NANOSECONDS, ServerError(status))
                        log(request, status.toString(), took, attempt)
                        "answered $status"
                    } catch (
                        @Suppress("TooGenericExceptionCaught") exception: Exception,
                    ) {
                        failed(request, exception, t0, attempt)
                    }
                val wait = Duration.ofMillis(backoff.apply(attempt))
                val elapsed = Duration.ofNanos(System.nanoTime() - started)
                if (attempt >= attempts || elapsed + wait + options.attemptTimeout > options.totalTimeout) refuse("$name $failure.")
                Thread.sleep(wait)
                attempt++
            }
        }

        // A failure of an attempt counts against the breaker and ends as 503 Eolent.Unavailable when no attempt is left.
        private fun failed(
            request: HttpRequest,
            exception: Exception,
            t0: Long,
            attempt: Int,
        ): String {
            val took = System.nanoTime() - t0
            // A host that resolves to an internal address at connection time (DNS rebinding): refused, not retried, and
            // not the service's failure, so the breaker's permit is given back.
            refusedIn(exception)?.let { refused ->
                if (options.circuitBreaker) breaker.releasePermission()
                log(request, "refused", took, attempt)
                throw refusedAddress(request, refused)
            }
            if (options.circuitBreaker) breaker.onError(took, java.util.concurrent.TimeUnit.NANOSECONDS, exception)
            log(request, exception.javaClass.simpleName, took, attempt)
            return "failed (${exception.javaClass.simpleName})"
        }

        private fun refusedIn(exception: Throwable): RefusedAddressException? =
            generateSequence(exception) { it.cause }.take(MAX_CAUSES).filterIsInstance<RefusedAddressException>().firstOrNull()

        // The reason (the address the host resolved to) goes to the log only: the caller learns that the address is refused.
        private fun refusedAddress(
            request: HttpRequest,
            refused: RefusedAddressException,
        ): PlatformException {
            logger.log(System.Logger.Level.WARNING, "outgoing client=$name host=${request.uri.host} refused: ${refused.message}")
            return unavailable("The address of the service $name is refused.", refused)
        }

        private fun checkAddress(request: HttpRequest) {
            try {
                addresses.check(request.uri)
            } catch (refused: RefusedAddressException) {
                log(request, "refused", 0, 1)
                throw refusedAddress(request, refused)
            }
        }

        // One line per attempt: never the query, a header or a body.
        private fun log(
            request: HttpRequest,
            outcome: String,
            nanos: Long,
            attempt: Int,
        ) {
            logger.log(
                System.Logger.Level.INFO,
                "outgoing client=$name method=${request.method} path=${request.uri.rawPath.ifEmpty { "/" }} outcome=$outcome " +
                    "durationMs=${nanos / NANOS_PER_MILLI} attempt=$attempt",
            )
        }

        private class ServerError(
            status: Int,
        ) : RuntimeException("status $status")

        private companion object {
            val SAFE = setOf(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS)
            const val SERVER_ERROR = 500
            const val RANDOMIZATION = 0.5
            const val NANOS_PER_MILLI = 1_000_000L
            const val MAX_CAUSES = 8
        }
    }

    // The spans and metrics of the calls name the address without its query, like the log line: a query may carry a key.
    private object WithoutQuery : DefaultClientRequestObservationConvention() {
        override fun uri(context: ClientRequestObservationContext): KeyValue {
            val template = super.uri(context)
            return KeyValue.of(template.key, template.value.substringBefore('?'))
        }

        override fun requestUri(context: ClientRequestObservationContext): KeyValue {
            val full = super.requestUri(context)
            val uri = context.carrier?.uri ?: return full
            return KeyValue.of(full.key, java.net.URI(uri.scheme, uri.rawAuthority, uri.rawPath, null, null).toString())
        }
    }

    private companion object {
        const val WINDOW = 20

        fun unavailable(
            detail: String,
            cause: Throwable? = null,
        ) = PlatformException(PlatformErrors.UNAVAILABLE, detail, cause)

        fun refuse(detail: String): Nothing = throw unavailable(detail)
    }
}
