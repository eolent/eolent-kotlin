package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import java.util.UUID

/** The claims of an Eolent access token that the kernel reads, under the names the token issuer writes them. */
public object EolentClaims {
    /** The principal's id. */
    public const val SUBJECT: String = "sub"

    /** The tenant a tenant principal belongs to; absent for a host principal. */
    public const val TENANT: String = "tenant_id"

    /** `agent` for an AI agent acting for a user; absent or `user` otherwise. */
    public const val PRINCIPAL_TYPE: String = "principal_type"

    /** The user an agent acts for. */
    public const val ON_BEHALF_OF: String = "on_behalf_of"

    private val CANONICAL_UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /**
     * The caller the claims describe: an agent when `principal_type` is `agent` (with `tenant_id` and `on_behalf_of`),
     * a user when there is `tenant_id` (and `principal_type` is `user` or absent), a host principal when there is
     * neither. Null when the claims are not a valid principal. A claim
     * that is present but not a UUID fails closed: it never falls through to a reading with less privilege checking,
     * such as a user token with a broken tenant claim being taken for a host principal.
     *
     * In a `single` deployment ([tenancy], hub `spec/tenancy.md` section 2a) there are no host principals: a token
     * without `tenant_id` is a user (or agent) of the built-in tenant, and a `tenant_id` that is present must be it.
     */
    public fun callerOf(
        claims: Map<String, Any?>,
        tenancy: TenancyOptions = TenancyOptions(),
    ): Caller? {
        val builtIn = tenancy.builtInTenantId ?: return read(claims)
        // Only an absent claim means the built-in tenant; whatever is there is read as it is and must be that tenant.
        val bound = if (TENANT in claims) claims else claims + (TENANT to builtIn.toString())
        return read(bound)?.takeIf { it.tenantId == builtIn }
    }

    private fun read(claims: Map<String, Any?>): Caller? {
        val id = uuid(claims[SUBJECT]) ?: return null
        // Present means present: a tenant_id that is there but null is malformed, not absent.
        val tenant = if (TENANT !in claims) null else uuid(claims[TENANT]) ?: return null
        // Like tenant_id: a principal_type that is there but null is malformed, not absent.
        if (PRINCIPAL_TYPE in claims && claims[PRINCIPAL_TYPE] == null) return null
        return when (claims[PRINCIPAL_TYPE]) {
            "agent" -> {
                val onBehalfOf = uuid(claims[ON_BEHALF_OF]) ?: return null
                tenant?.let { Caller(PrincipalKind.AGENT, id, it, onBehalfOf) }
            }

            null -> {
                if (tenant != null) Caller(PrincipalKind.USER, id, tenant) else Caller(PrincipalKind.HOST, id)
            }

            // A token that says it is a user's needs the user's tenant: without one it is refused, never a host principal.
            "user" -> {
                tenant?.let { Caller(PrincipalKind.USER, id, it) }
            }

            else -> {
                null
            }
        }
    }

    private fun uuid(value: Any?): UUID? = (value as? String)?.takeIf { CANONICAL_UUID.matches(it) }?.let(UUID::fromString)
}

/** Verifies a bearer token and says who it belongs to. */
public fun interface BearerAuthenticator {
    /** The caller of [token], or null when the token is not valid (a bad signature, expired, or not an Eolent principal). */
    public fun authenticate(token: String): Caller?

    public companion object {
        /** No token issuer is configured: every token is refused, so nothing is accepted by mistake. */
        public val NONE: BearerAuthenticator = BearerAuthenticator { null }
    }
}

/**
 * Turns the claims of a verified token into the claims the kernel reads ([EolentClaims]). An identity provider's `sub` is
 * its own id of the person, not an Eolent principal id: a module that keeps the principals (the identity module) maps one
 * to the other. Null refuses the token (401). A failure of the mapping itself, such as its database being unreachable,
 * is thrown: it is not a bad token. An [com.eolentislabs.eolent.kernel.errors.EolentException] it throws is the answer
 * of a request whose operation needs a caller (for example `429 Eolent.RateLimited`); a public operation answers as
 * it would without a token.
 */
public fun interface TokenClaimsMapping {
    /** The claims for [EolentClaims.callerOf], or null when the token belongs to nobody who may sign in. */
    public fun map(claims: Map<String, Any?>): Map<String, Any?>?

    public companion object {
        /**
         * The token's claims are the kernel's as they are: tokens this application signs itself
         * ([com.eolentislabs.eolent.web.platform.OwnTokenIssuer]).
         */
        public val UNCHANGED: TokenClaimsMapping = TokenClaimsMapping { it }
    }
}

/**
 * A [BearerAuthenticator] for JWT access tokens, verified by [decoder] (signature, expiry and the configured issuer), whose
 * claims [mapping] turns into the kernel's.
 */
public class JwtBearerAuthenticator(
    private val decoder: JwtDecoder,
    private val tenancy: TenancyOptions = TenancyOptions(),
    private val mapping: TokenClaimsMapping = TokenClaimsMapping.UNCHANGED,
) : BearerAuthenticator {
    override fun authenticate(token: String): Caller? {
        val claims = decode(token) ?: return null
        return mapping.map(claims)?.let { EolentClaims.callerOf(it, tenancy) }
    }

    // Any failure to decode or check the token refuses it (401); none may turn into a 500 or let the request through.
    @Suppress("TooGenericExceptionCaught")
    private fun decode(token: String): Map<String, Any?>? =
        try {
            decoder.decode(token).claims
        } catch (_: JwtException) {
            null
        } catch (exception: RuntimeException) {
            log.log(System.Logger.Level.WARNING, "A bearer token could not be checked; it is refused", exception)
            null
        }

    private val log: System.Logger = System.getLogger(JwtBearerAuthenticator::class.java.name)
}
