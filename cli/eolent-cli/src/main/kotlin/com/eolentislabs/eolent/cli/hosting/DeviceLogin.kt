@file:Suppress("ThrowsCount", "TooManyFunctions", "CyclomaticComplexMethod", "MagicNumber")

package com.eolentislabs.eolent.cli.hosting

import tools.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.time.Duration

/** What the Console says the command line signs in with (`GET /api/v1/cli/configuration`). */
internal data class CliConfiguration(
    val authority: String,
    val audience: String,
    val clientId: String,
    val scope: String,
)

/**
 * The device flow of RFC 8628: the person gets an address and a code, enters the code in a browser on any computer, and
 * this polls the provider's token endpoint until it is done. It asks only what the Console and the provider's published
 * description name, and never sends a token or a code over anything but https.
 */
internal object DeviceLogin {
    private const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    private const val DEFAULT_INTERVAL = 5L
    private const val DEFAULT_LIFETIME = 900L
    private const val DEFAULT_ACCESS_LIFETIME = 3600L
    private const val SLOW_DOWN_SECONDS = 5L
    private const val MIN_INTERVAL = 1L
    private const val MAX_INTERVAL = 60L
    private const val MIN_LIFETIME = 30L
    private const val MAX_LIFETIME = 3600L

    fun run(
        environment: HostingEnvironment,
        serverAddress: String,
    ): StoredLogin {
        val server = CredentialStore.normalize(serverAddress)
        requireSecure(server)
        val configuration = readConfiguration(environment.http, server)
        requireSecure(configuration.authority)

        val metadata =
            getJson(
                environment.http,
                configuration.authority.trimEnd('/') + "/.well-known/openid-configuration",
                "The identity provider's description could not be read",
            )
        val deviceEndpoint = metadata.textOf("device_authorization_endpoint")
        val tokenEndpoint = metadata.textOf("token_endpoint")
        if (tokenEndpoint == null || deviceEndpoint == null) {
            throw LoginException(
                "The identity provider of this installation does not offer the device sign-in (it has no device_authorization_endpoint). " +
                    "A build server can set EOLENT_TOKEN to a token of its own instead.",
            )
        }
        requireSecure(deviceEndpoint)
        requireSecure(tokenEndpoint)

        val started = post(environment, deviceEndpoint, "client_id" to configuration.clientId, "scope" to configuration.scope)
        val startedBody = readOrThrow(started, "The identity provider refused to start the sign-in")
        val deviceCode = startedBody.textOf("device_code") ?: throw LoginException("The identity provider's answer has no device_code.")
        val userCode = startedBody.textOf("user_code") ?: throw LoginException("The identity provider's answer has no user_code.")
        val address =
            startedBody.textOf("verification_uri_complete") ?: startedBody.textOf("verification_uri")
                ?: startedBody.textOf("verification_url")
                ?: throw LoginException("The identity provider's answer has no verification address.")
        var interval = (startedBody.numberOf("interval")?.toLong() ?: DEFAULT_INTERVAL).coerceIn(MIN_INTERVAL, MAX_INTERVAL)
        val lifetime = (startedBody.numberOf("expires_in")?.toLong() ?: DEFAULT_LIFETIME).coerceIn(MIN_LIFETIME, MAX_LIFETIME)

        environment.prompt.println("To sign in, open $address and enter the code $userCode (it is valid for ${lifetime / 60} minutes).")
        environment.prompt.flush()

        val deadline = environment.now().plusSeconds(lifetime)
        while (true) {
            environment.delay(Duration.ofSeconds(interval))
            if (!environment.now().isBefore(deadline)) {
                throw LoginException("The code ended before the sign-in was finished. Run `eolent login $server` again.")
            }
            val poll =
                post(
                    environment,
                    tokenEndpoint,
                    "grant_type" to DEVICE_GRANT,
                    "client_id" to configuration.clientId,
                    "device_code" to deviceCode,
                )
            val body = parse(poll)
            if (poll.success) {
                return stored(environment, server, tokenEndpoint, configuration.clientId, configuration.scope, body, null)
            }
            when (body.textOf("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += SLOW_DOWN_SECONDS
                "expired_token" -> throw LoginException("The code ended before the sign-in was finished. Run `eolent login $server` again.")
                "access_denied" -> throw LoginException("The sign-in was refused at the identity provider.")
                else -> throw LoginException("The identity provider refused the sign-in${reason(body)}.")
            }
        }
    }

    fun refresh(
        environment: HostingEnvironment,
        login: StoredLogin,
    ): StoredLogin {
        val answer =
            post(
                environment,
                login.tokenEndpoint,
                "grant_type" to "refresh_token",
                "client_id" to login.clientId,
                "refresh_token" to login.refreshToken.orEmpty(),
                "scope" to login.scope,
            )
        val body = parse(answer)
        if (!answer.success) {
            throw LoginException("The sign-in could not be renewed${reason(body)}. Run `eolent login ${login.server}` again.")
        }
        return stored(environment, login.server, login.tokenEndpoint, login.clientId, login.scope, body, login.refreshToken)
    }

    /** Tokens travel only over https; a Console on this computer may use http://localhost. */
    fun requireSecure(address: String) {
        val uri = runCatching { URI(address) }.getOrNull()
        val host = uri?.host
        val secure = uri != null && host != null && (uri.scheme == "https" || (uri.scheme == "http" && isLoopback(host)))
        if (!secure) {
            throw LoginException(
                "$address is not an https address. The command line sends tokens only over " +
                    "https (a Console on this computer may use http://localhost).",
            )
        }
    }

    // The names and literals of this computer only: no name is looked up, so that a wrong address is refused without the network.
    private fun isLoopback(host: String): Boolean {
        val bare = host.trim('[', ']')
        return bare.equals("localhost", ignoreCase = true) || bare == "::1" || Regex("""127(\.\d{1,3}){3}""").matches(bare)
    }

    private fun readConfiguration(
        http: Http,
        server: String,
    ): CliConfiguration {
        val answer =
            try {
                http.send("GET", "$server/api/v1/cli/configuration", mapOf("Accept" to "application/json"), null)
            } catch (exception: IOException) {
                throw LoginException("$server could not be reached (${exception.message}).", exception)
            }
        if (answer.status == 404) {
            throw LoginException(
                "This installation does not allow the command line yet: its operator has not " +
                    "set the command line's client (Applications__Cli__ClientId).",
            )
        }
        if (!answer.success) {
            throw LoginException(
                "$server answered ${answer.status} to the question what the command line signs in with. Is that the address of a Console?",
            )
        }
        val body = runCatching { hostingJson.readTree(answer.text) }.getOrNull()
        val authority = body.textOf("authority")
        val clientId = body.textOf("clientId")
        if (authority.isNullOrEmpty() ||
            clientId.isNullOrEmpty()
        ) {
            throw LoginException("The Console's description of the sign-in is incomplete.")
        }
        return CliConfiguration(authority, body.textOf("audience").orEmpty(), clientId, body.textOf("scope").orEmpty())
    }

    private fun getJson(
        http: Http,
        address: String,
        failure: String,
    ): JsonNode {
        val answer =
            try {
                http.send("GET", address, mapOf("Accept" to "application/json"), null)
            } catch (exception: IOException) {
                throw LoginException("$failure (${exception.message}).", exception)
            }
        return readOrThrow(answer, failure)
    }

    private fun readOrThrow(
        answer: HttpAnswer,
        failure: String,
    ): JsonNode {
        val body = parse(answer)
        if (!answer.success) throw LoginException("$failure (${answer.status}${reason(body)}).")
        return body
    }

    private fun post(
        environment: HostingEnvironment,
        address: String,
        vararg fields: Pair<String, String>,
    ): HttpAnswer {
        val form = fields.joinToString("&") { (name, value) -> encode(name) + "=" + encode(value) }
        return try {
            environment.http.send(
                "POST",
                address,
                mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
                form.toByteArray(Charsets.UTF_8),
            )
        } catch (exception: IOException) {
            throw LoginException("$address could not be reached (${exception.message}).", exception)
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    // An answer that is not JSON reads as an empty object: its status says enough.
    private fun parse(answer: HttpAnswer): JsonNode =
        runCatching { hostingJson.readTree(answer.text) }.getOrNull() ?: hostingJson.createObjectNode()

    private fun reason(body: JsonNode): String = body.textOf("error")?.let { ": $it" }.orEmpty()

    private fun stored(
        environment: HostingEnvironment,
        server: String,
        tokenEndpoint: String,
        clientId: String,
        scope: String,
        body: JsonNode,
        previousRefresh: String?,
    ): StoredLogin {
        val access = body.textOf("access_token") ?: throw LoginException("The identity provider's answer has no access token.")
        return StoredLogin(
            server = server,
            tokenEndpoint = tokenEndpoint,
            clientId = clientId,
            accessToken = access,
            expiresAt = environment.now().plusSeconds((body.numberOf("expires_in") ?: DEFAULT_ACCESS_LIFETIME.toInt()).toLong()),
            refreshToken = body.textOf("refresh_token") ?: previousRefresh,
            scope = scope,
        )
    }
}
