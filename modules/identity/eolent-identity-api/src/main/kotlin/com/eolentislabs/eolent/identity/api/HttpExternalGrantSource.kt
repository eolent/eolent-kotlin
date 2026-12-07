package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.ExternalCheck
import com.eolentislabs.eolent.identity.application.ExternalGrantSource
import com.eolentislabs.eolent.identity.application.ExternalGrantsUnavailableException
import com.eolentislabs.eolent.identity.application.ExternalSubject
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Asks a company's permission service over HTTP, one `GET` per check (the checks of one computation at once):
 * [checkUri] with `{issuer}`, `{subject}`, `{tenant}`, `{resource}` and `{verb}` filled in (URL-encoded), and the answer read at the JSON Pointer [allowedPointer]
 * (`true` passes). Only a 2xx answer with a boolean there counts; any other answer, a timeout or an unreadable body means
 * the service could not answer (`503`), never a refusal and never a pass, so a wrong URI shows up as an outage.
 */
public class HttpExternalGrantSource(
    private val checkUri: String,
    private val allowedPointer: String,
    timeout: Duration,
) : ExternalGrantSource {
    private val client: RestClient =
        RestClient
            .builder()
            .requestFactory(
                JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build()).apply { setReadTimeout(timeout) },
            ).build()
    private val mapper = JsonMapper.builder().build()

    override fun allowed(
        subject: ExternalSubject,
        checks: Collection<ExternalCheck>,
    ): Set<ExternalCheck> {
        val asked = checks.distinct()
        if (asked.size <= 1) return asked.filter { ask(subject, it) }.toSet()
        // The checks are asked at once, so a cold permission computation waits for the slowest answer, not for their sum.
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val answers = asked.map { check -> executor.submit<Boolean> { ask(subject, check) } }
            asked
                .zip(answers)
                .filter { (_, answer) -> answered(answer) }
                .map { it.first }
                .toSet()
        }
    }

    private fun answered(answer: Future<Boolean>): Boolean =
        try {
            answer.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

    @Suppress("TooGenericExceptionCaught")
    private fun ask(
        subject: ExternalSubject,
        check: ExternalCheck,
    ): Boolean {
        val body =
            try {
                client
                    .get()
                    .uri(URI.create(expand(subject, check)))
                    .retrieve()
                    .body(String::class.java)
            } catch (failure: RuntimeException) {
                // A non-2xx answer, a timeout, a refused connection, a check URI that is no URI once filled in: the
                // service could not answer.
                throw ExternalGrantsUnavailableException("The permission service did not answer.", failure)
            }
        val node = body?.let { runCatching { mapper.readTree(it).at(allowedPointer) }.getOrNull() }
        if (node == null || !node.isBoolean) {
            throw ExternalGrantsUnavailableException("The permission service's answer has no boolean at $allowedPointer.")
        }
        return node.booleanValue()
    }

    private fun expand(
        subject: ExternalSubject,
        check: ExternalCheck,
    ): String =
        mapOf(
            "{issuer}" to subject.issuer,
            "{subject}" to subject.subject,
            "{tenant}" to subject.tenantId?.toString().orEmpty(),
            "{resource}" to check.resource,
            "{verb}" to check.verb,
        ).entries.fold(checkUri) { uri, (name, value) -> uri.replace(name, URLEncoder.encode(value, Charsets.UTF_8)) }
}
