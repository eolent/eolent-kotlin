package com.eolentislabs.eolent.cli.hosting

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets

/** The JSON the hosting commands read and write. */
internal val hostingJson: JsonMapper = JsonMapper.builder().build()

/** The text of the string property [name] of an object, or null. */
internal fun JsonNode?.textOf(name: String): String? = this?.get(name)?.takeIf { it.isString }?.asString()

/** A whole number property that is a number or a text of digits, or null. */
internal fun JsonNode?.numberOf(name: String): Int? {
    val value = this?.get(name) ?: return null
    return when {
        value.isNumber -> value.asInt()
        value.isString -> value.asString().trim().toIntOrNull()
        else -> null
    }
}

/** What the Console answered: the status, and the body when it was JSON. */
internal class ConsoleAnswer(
    val status: Int,
    val body: JsonNode?,
) {
    val success: Boolean get() = status in 200..299

    val code: String? get() = body.textOf("code")

    /** The title and the detail of a problem answer (the title is left out when the detail already says it), with the status. */
    val message: String
        get() {
            val detail = body.textOf("detail")
            val title = body.textOf("title")
            val reason =
                when {
                    detail != null && title != null && !detail.contains(title, ignoreCase = true) -> title.trimEnd('.') + ": " + detail
                    detail != null -> detail
                    else -> title ?: code ?: "no reason given"
                }
            return "$reason ($status)"
        }

    fun text(name: String): String? = body.textOf(name)
}

/** A call to a Console with the person's token. */
internal class ConsoleClient(
    private val http: Http,
    private val server: String,
    private val token: String,
) {
    fun send(
        method: String,
        path: String,
        content: ByteArray?,
        contentType: String?,
        idempotencyKey: String?,
        ifMatch: String?,
    ): ConsoleAnswer {
        val headers = linkedMapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
        contentType?.let { headers["Content-Type"] = it }
        idempotencyKey?.let { headers["Idempotency-Key"] = it }
        ifMatch?.let { headers["If-Match"] = "\"$it\"" }
        val answer = http.send(method, server + path, headers, content)
        // Not JSON (a proxy's page): the status says enough.
        val body = answer.text.takeIf { it.isNotEmpty() }?.let { runCatching { hostingJson.readTree(it) }.getOrNull() }
        return ConsoleAnswer(answer.status, body)
    }

    fun json(
        method: String,
        path: String,
        body: Any,
        idempotencyKey: String? = null,
        ifMatch: String? = null,
    ): ConsoleAnswer =
        send(
            method,
            path,
            hostingJson.writeValueAsString(body).toByteArray(StandardCharsets.UTF_8),
            if (method == "PATCH") "application/merge-patch+json" else "application/json",
            idempotencyKey,
            ifMatch,
        )

    fun get(path: String): ConsoleAnswer = send("GET", path, null, null, null, null)
}
