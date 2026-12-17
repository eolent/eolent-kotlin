package com.eolentislabs.eolent.http

import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure
import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailureKind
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
 * `docs/plans/outgoing-client-auth.md`): a header the request already carries wins; the credential and the header
 * settings go only to the origin (scheme, host and port) of the client's base address, and with `require-https` only over
 * `https`. A setting without a value stops the call with [OutgoingCallFailure] of the kind
 * [OutgoingCallFailureKind.NotConfigured] (`503 Eolent.Unavailable` when not caught), naming the setting, never a value;
 * an optional header setting without one sends the header empty. A conditional header is sent while its setting is true.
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
        val settingHeaders =
            options.headerSettings.map { (header, setting) -> SettingHeader(header, setting, optional = false) } +
                options.optionalHeaderSettings.map { (header, setting) -> SettingHeader(header, setting, optional = true) }
        val missing = settingHeaders.filter { request.headers.getFirst(it.header) == null }
        val conditional = options.conditionalHeaders.filter { request.headers.getFirst(it.header) == null }
        if (authHeader != null || missing.isNotEmpty() || conditional.isNotEmpty()) {
            val settings = checkNotNull(settings) { "The client $name reads settings, and the application has no Settings." }
            // A fixed value, like headers: sent to any target, while its setting reads true for this call.
            for (turnedOn in conditional) {
                if (turnedOnFor(settings, turnedOn)) request.headers.set(turnedOn.header, turnedOn.value)
            }
            if (authHeader != null || missing.isNotEmpty()) {
                val carriesCredential = addFromSettings(request, settings, authHeader, missing)
                if (carriesCredential && requireHttps && !request.uri.scheme.equals("https", ignoreCase = true)) {
                    throw notConfigured("The client \"$name\" sends a credential only over https; the call was not sent.")
                }
            }
        }
        return execution.execute(request, body)
    }

    private data class SettingHeader(
        val header: String,
        val setting: String,
        val optional: Boolean,
    )

    // Adds the header settings and the credential; true when one with a value was added (both are credentials).
    private fun addFromSettings(
        request: HttpRequest,
        settings: Settings,
        authHeader: String?,
        settingHeaders: List<SettingHeader>,
    ): Boolean {
        val ownOrigin = sameOrigin(baseAddress(settings), request.uri)
        if (!ownOrigin) {
            if (authHeader != null || settingHeaders.isNotEmpty()) warnOtherOrigin()
            return false
        }
        // A tenant that set the base address gets only its own credential there, never the deployment's (hub ADR 0022 decision 5).
        val tenantAddress = options.baseAddressSetting?.let { setByTenant(settings, it) } == true
        val secrets = settings.secretNames.toSet()
        // A header setting may hold a token whatever its declared type, so it is a credential like every setting of the
        // authentication (Basic's user is a plain string). A value every call needs that is not a credential belongs in headers.
        // An optional one without a value (on a tenant's address: without the tenant's own value) is sent empty.
        var carries = false
        for ((header, setting, optional) in settingHeaders) {
            val value =
                when {
                    !optional -> valueOf(settings, setting, setting in secrets, tenantAddress)
                    tenantAddress && !setByTenant(settings, setting) -> ""
                    else -> read(settings, setting, setting in secrets).orEmpty()
                }
            request.headers.set(header, value)
            carries = carries || value.isNotEmpty()
        }
        if (authHeader != null) {
            val values = options.authentication.settings.map { valueOf(settings, it, it in secrets, tenantAddress) }
            request.headers.set(authHeader, options.authentication.value(values))
        }
        return authHeader != null || carries
    }

    private fun baseAddress(settings: Settings): URI? =
        options.baseUrl?.let { URI.create(it) }
            ?: options.baseAddressSetting
                ?.let { settings.string(it) }
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { URI.create(it) }.getOrNull() }

    // The value to send; on an address the tenant set it must be the tenant's own.
    private fun valueOf(
        settings: Settings,
        setting: String,
        secret: Boolean,
        tenantAddress: Boolean,
    ): String {
        if (tenantAddress) requireTenantsOwn(settings, setting)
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
            throw notConfigured(
                "The base address of the client \"$name\" is set by the tenant, so it gets only the tenant's own value of the " +
                    "setting $setting, and the tenant has none; the call was not sent.",
            )
        }
    }

    private fun require(
        settings: Settings,
        setting: String,
        secret: Boolean,
    ): String {
        val value = read(settings, setting, secret)
        if (value.isNullOrBlank()) {
            throw notConfigured("The client \"$name\" needs the setting $setting, which has no value; the call was not sent.")
        }
        return value
    }

    private fun read(
        settings: Settings,
        setting: String,
        secret: Boolean,
    ): String? = if (secret) settings.secret(setting) else settings.string(setting)

    private fun notConfigured(message: String) = OutgoingCallFailure(OutgoingCallFailureKind.NotConfigured, message, client = name)

    // A setting that no installed module declares, or one that is not boolean, is the client's mistake: nothing is sent.
    private fun turnedOnFor(
        settings: Settings,
        header: ConditionalHeader,
    ): Boolean =
        try {
            settings.boolean(header.whenSetting)
        } catch (e: IllegalArgumentException) {
            throw OutgoingCallFailure(
                OutgoingCallFailureKind.NotConfigured,
                "The client \"$name\" sends the header ${header.header} while the setting ${header.whenSetting} is true, " +
                    "and that is not a declared boolean setting; the call was not sent.",
                e,
                client = name,
            )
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
