package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.util.UUID

/** The settings of an Eolent application, under `eolent.*`. */
@ConfigurationProperties("eolent")
public data class EolentProperties(
    val tenancy: Tenancy = Tenancy(),
    val jwt: Jwt = Jwt(),
    val events: Events = Events(),
    val list: ListSettings = ListSettings(),
    val access: Access = Access(),
) {
    /** Permission checks (hub `spec/permissions.md`). */
    public data class Access(
        /**
         * Lets host-level roles name tenant permissions, which count while the host principal acts within a tenant
         * (off by default). For operators that read a tenant's data, and for the conformance fixtures' operator.
         */
        val hostPrincipalsMayHoldTenantPermissions: Boolean = false,
    )

    /** List operations (hub `spec/api-conventions.md` section 5). */
    public data class ListSettings(
        /**
         * The AES-256 key of the cursors, 32 bytes in Base64, the same on every instance. Unset, each start uses a new
         * random key: cursors then end with a restart and do not work across instances.
         */
        val cursorKey: String? = null,
        /** How long a cursor is valid. */
        val cursorLifetime: java.time.Duration = java.time.Duration.ofHours(1),
    ) {
        override fun toString(): String =
            "ListSettings(cursorKey=${if (cursorKey == null) "null" else "****"}, cursorLifetime=$cursorLifetime)"
    }

    /** Tenant resolution (hub `spec/tenancy.md` section 2). */
    public data class Tenancy(
        /** `<label>.<baseDomain>` selects a tenant by slug; unset turns host-name resolution off. */
        val baseDomain: String? = null,
        /** Labels that never take part in resolution, for example `api` or `www`. */
        val reservedLabels: Set<String> = emptySet(),
        /** The one tenant of a `multi` deployment that serves one tenant. */
        @Deprecated("Use eolent.tenancy.mode=single. The hub removes the fixed tenant.")
        val fixedTenantId: UUID? = null,
        /** `single` or `multi` (hub `spec/tenancy.md` section 2a). */
        val mode: TenancyMode = TenancyMode.MULTI,
        /** The one tenant of a `single` deployment; never the nil UUID. */
        val builtInTenantId: UUID? = null,
        /** The built-in tenant's display name. */
        val builtInTenantName: String? = null,
    )

    /**
     * How bearer tokens are verified: by the identity provider's keys ([jwkSetUri], or [issuerUri] to discover them) or
     * by [secret], a shared HS256 key for tokens this application signs itself (development and own tokens), never by
     * both. With none of them, every token is refused. The signature, the expiry and, with [issuerUri], the issuer are
     * always checked; the audience only when [audience] is set, so a deployment whose identity provider issues tokens
     * for other applications too sets it.
     */
    public data class Jwt(
        val issuerUri: String? = null,
        val jwkSetUri: String? = null,
        val secret: String? = null,
        /** When set, a token must name it in `aud`. */
        val audience: String? = null,
    ) {
        // The shared key never appears in a log of the configuration.
        override fun toString(): String =
            "Jwt(issuerUri=$issuerUri, jwkSetUri=$jwkSetUri, secret=${if (secret == null) "null" else "****"}, audience=$audience)"
    }

    /** The event envelope (hub `spec/events.md`). */
    public data class Events(
        /** Resolves a relative `dataSchema` of a manifest event; it ends with `/`. */
        val schemaBaseUri: URI? = null,
    )
}
