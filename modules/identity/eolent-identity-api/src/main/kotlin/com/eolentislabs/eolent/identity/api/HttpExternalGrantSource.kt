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

/**
 * Asks a company's permission service over HTTP, one `GET` per check: [checkUri] with `{issuer}`, `{subject}`,
 * `{tenant}`, `{resource}` and `{verb}` filled in (URL-encoded), and the answer read at the JSON Pointer [allowedPointer]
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
    ): Set<ExternalCheck> = checks.filter { ask(subject, it) }.toSet()

    @Suppress("TooGenericExceptionCaught")
    private fun ask(
        subject: ExternalSubject,
        check: ExternalCheck,
    ): Boolean {
        val uri = URI.create(expand(subject, check))
        val body =
            try {
                client
                    .get()
                    .uri(uri)
                    .retrieve()
                    .body(String::class.java)
            } catch (failure: RuntimeException) {
                // A non-2xx answer, a timeout, a refused connection: the service could not answer.
                throw ExternalGrantsUnavailableException("The permission service did not answer at ${uri.host}.", failure)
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
