package com.eolentislabs.eolent.web

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.util.UUID

/** The settings of an Eolent application, under `eolent.*`. */
@ConfigurationProperties("eolent")
public data class EolentProperties(
    val tenancy: Tenancy = Tenancy(),
    val jwt: Jwt = Jwt(),
    val events: Events = Events(),
) {
    /** Tenant resolution (hub `spec/tenancy.md` section 2). */
    public data class Tenancy(
        /** `<label>.<baseDomain>` selects a tenant by slug; unset turns host-name resolution off. */
        val baseDomain: String? = null,
        /** Labels that never take part in resolution, for example `api` or `www`. */
        val reservedLabels: Set<String> = emptySet(),
        /** The one tenant of a single-tenant deployment. */
        val fixedTenantId: UUID? = null,
    )

    /**
     * How bearer tokens are verified. Either the identity provider's keys ([jwkSetUri], or [issuerUri] to discover
     * them), or [secret], a shared HS256 key for tokens this application signs itself (development and own tokens).
     * With none of them, every token is refused.
     */
    public data class Jwt(
        val issuerUri: String? = null,
        val jwkSetUri: String? = null,
        val secret: String? = null,
        /** When set, a token must name it in `aud`. */
        val audience: String? = null,
    )

    /** The event envelope (hub `spec/events.md`). */
    public data class Events(
        /** Resolves a relative `dataSchema` of a manifest event; it ends with `/`. */
        val schemaBaseUri: URI? = null,
    )
}
