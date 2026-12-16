package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse
import java.net.URI
import java.util.Base64

/**
 * How a client authenticates its calls (hub plan `docs/plans/outgoing-client-auth.md`): the kernel reads the named
 * settings for every request, in the tenant context of the call, and adds the header only to requests to the client's own
 * origin. A header the request already carries wins: the kernel then adds nothing under that name.
 */
public sealed class OutgoingAuthentication {
    /** The header this authentication sets, or null for [None]. */
    internal abstract val header: String?

    /** The settings it reads, in the order [value] takes them. */
    internal abstract val settings: List<String>

    internal abstract fun value(values: List<String>): String

    /** No credential (the default). */
    public data object None : OutgoingAuthentication() {
        override val header: String? = null
        override val settings: List<String> = emptyList()

        override fun value(values: List<String>): String = ""
    }

    /** The value of the secret setting [setting] as it is, in the header [headerName]. */
    public data class ApiKeyHeader(
        val setting: String,
        val headerName: String = "X-Api-Key",
    ) : OutgoingAuthentication() {
        init {
            require(setting.isNotBlank() && headerName.isNotBlank()) { "An API key header names its setting and its header." }
        }

        override val header: String = headerName
        override val settings: List<String> = listOf(setting)

        override fun value(values: List<String>): String = values[0]
    }

    /** `Authorization: Bearer` with the value of the secret setting [setting]. */
    public data class Bearer(
        val setting: String,
    ) : OutgoingAuthentication() {
        init {
            require(setting.isNotBlank()) { "Bearer names its setting." }
        }

        override val header: String = AUTHORIZATION
        override val settings: List<String> = listOf(setting)

        override fun value(values: List<String>): String = "Bearer ${values[0]}"
    }

    /**
     * `Authorization: Basic` with the user of the setting [userSetting] and the password of the secret setting
     * [passwordSetting].
     */
    public data class Basic(
        val userSetting: String,
        val passwordSetting: String,
    ) : OutgoingAuthentication() {
        init {
            require(userSetting.isNotBlank() && passwordSetting.isNotBlank()) {
                "Basic names the settings of the user and the password."
            }
        }

        override val header: String = AUTHORIZATION
        override val settings: List<String> = listOf(userSetting, passwordSetting)

        override fun value(values: List<String>): String =
            "Basic " + Base64.getEncoder().encodeToString("${values[0]}:${values[1]}".toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}

/**
 * Adds the client's authentication, fixed headers and header settings to a request (hub plan
 * `docs/plans/outgoing-client-auth.md`): a header the request already carries wins; the credential and the secret header
 * settings go only to the origin (scheme, host and port) of the client's base address, and with `require-https` only over
 * `https`. A setting without a value stops the call with `503 Eolent.Unavailable` naming the setting, never a value.
 */
internal class OutgoingCredentials(
    private val name: String,
    private val options: OutgoingCallOptions,
    private val settings: Settings?,
    private val requireHttps: Boolean,
    private val warnOtherOrigin: () -> Unit,
) : ClientHttpRequestInterceptor {
    override fun intercept(
        request: HttpRequest,
        body: ByteArray,
        execution: ClientHttpRequestExecution,
    ): ClientHttpResponse {
        for ((header, value) in options.headers) {
            if (request.headers.getFirst(header) == null) request.headers.set(header, value)
        }
        val authHeader = options.authentication.header?.takeIf { request.headers.getFirst(it) == null }
        val settingHeaders = options.headerSettings.filterKeys { request.headers.getFirst(it) == null }
        if (authHeader != null || settingHeaders.isNotEmpty()) {
            val settings = checkNotNull(settings) { "The client $name reads settings, and the application has no Settings." }
            val carriesCredential = addFromSettings(request, settings, authHeader, settingHeaders)
            if (carriesCredential && requireHttps && !request.uri.scheme.equals("https", ignoreCase = true)) {
                throw PlatformException(PlatformErrors.UNAVAILABLE, "The client $name sends a credential only over https.")
            }
        }
        return execution.execute(request, body)
    }

    // Adds the header settings and the credential; true when a secret was added.
    private fun addFromSettings(
        request: HttpRequest,
        settings: Settings,
        authHeader: String?,
        settingHeaders: Map<String, String>,
    ): Boolean {
        val ownOrigin = sameOrigin(baseAddress(settings), request.uri)
        val secrets = settings.secretNames.toSet()
        if (!ownOrigin && (authHeader != null || settingHeaders.isNotEmpty())) warnOtherOrigin()
        // A tenant that set the base address gets only its own credential there, never the deployment's (hub ADR 0022 decision 5).
        val tenantAddress = ownOrigin && options.baseAddressSetting?.let { setByTenant(settings, it) } == true
        var carriesCredential = false
        for ((header, setting) in settingHeaders) {
            // A header setting may hold a token whatever its declared type: it goes only where the credential goes.
            val secret = setting in secrets
            if (!ownOrigin) continue
            request.headers.set(header, valueOf(settings, setting, secret, tenantAddress))
            carriesCredential = carriesCredential || secret
        }
        if (authHeader != null && ownOrigin) {
            // Every setting of the authentication is a credential, whatever its declared type (Basic's user is a plain string).
            val values =
                options.authentication.settings.map {
                    if (tenantAddress) requireTenantsOwn(settings, it)
                    require(settings, it, it in secrets)
                }
            request.headers.set(authHeader, options.authentication.value(values))
            carriesCredential = true
        }
        return carriesCredential
    }

    private fun baseAddress(settings: Settings): URI? =
        options.baseUrl?.let { URI.create(it) }
            ?: options.baseAddressSetting
                ?.let { settings.string(it) }
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { URI.create(it) }.getOrNull() }

    // The value to send; a secret for an address the tenant set must be the tenant's own.
    private fun valueOf(
        settings: Settings,
        setting: String,
        secret: Boolean,
        tenantAddress: Boolean,
    ): String {
        if (secret && tenantAddress) requireTenantsOwn(settings, setting)
        return require(settings, setting, secret)
    }

    // True when the tenant (or a user in it) set the setting, rather than the deployment.
    private fun setByTenant(
        settings: Settings,
        setting: String,
    ): Boolean = listOf(SettingLevel.USER, SettingLevel.TENANT).any { settings.state(setting, it).isSet }

    private fun requireTenantsOwn(
        settings: Settings,
        setting: String,
    ) {
        if (!setByTenant(settings, setting)) {
            throw PlatformException(
                PlatformErrors.UNAVAILABLE,
                "The base address of the client $name is set by the tenant, so it gets only the tenant's own value of the setting " +
                    "$setting, and the tenant has none; the call was not sent.",
            )
        }
    }

    private fun require(
        settings: Settings,
        setting: String,
        secret: Boolean,
    ): String {
        val value = if (secret) settings.secret(setting) else settings.string(setting)
        if (value.isNullOrBlank()) {
            throw PlatformException(
                PlatformErrors.UNAVAILABLE,
                "The client $name needs the setting $setting, which has no value; the call was not sent.",
            )
        }
        return value
    }

    internal companion object {
        fun sameOrigin(
            base: URI?,
            target: URI,
        ): Boolean =
            base != null &&
                base.scheme.equals(target.scheme, ignoreCase = true) &&
                base.host.equals(target.host, ignoreCase = true) &&
                port(base) == port(target)

        private fun port(uri: URI): Int =
            when {
                uri.port != -1 -> uri.port
                uri.scheme.equals("https", ignoreCase = true) -> HTTPS_PORT
                else -> HTTP_PORT
            }

        private const val HTTPS_PORT = 443
        private const val HTTP_PORT = 80
    }
}
