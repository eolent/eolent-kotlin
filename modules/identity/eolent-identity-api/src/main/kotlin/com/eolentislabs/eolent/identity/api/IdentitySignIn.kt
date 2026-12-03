package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.HostAccess
import com.eolentislabs.eolent.identity.application.PrincipalCache
import com.eolentislabs.eolent.identity.application.SignIn
import com.eolentislabs.eolent.identity.application.SignInResolver
import com.eolentislabs.eolent.identity.application.SignInResult
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.web.security.EolentClaims
import com.eolentislabs.eolent.web.security.TokenClaimsMapping
import java.util.UUID

/**
 * Turns the verified token of an identity provider into the claims the kernel reads. The provider's `sub` is its own id
 * of the person, not an Eolent principal id, so it is replaced by the id of the user of the tenant the token's tenant
 * claim names ([SignInResolver]); the provider's subject is kept as [PROVIDER_SUBJECT]. Refused (401): a person with no
 * user or a disabled one, a tenant claim that is not a UUID or names no tenant, and an agent's token. A token with no
 * tenant claim is a host operator's: it becomes the operator registered with its issuer and subject ([HostAccess]), or
 * is refused. Tokens of an issuer in [IdentityProperties.SignIn.principalIdIssuers] already carry the principal id and
 * pass as they are.
 */
public class IdentitySignIn(
    private val resolver: SignInResolver,
    private val cache: PrincipalCache,
    private val tenants: TenantLookup,
    private val settings: IdentityProperties.SignIn,
    private val host: HostAccess,
) : TokenClaimsMapping {
    override fun map(claims: Map<String, Any?>): Map<String, Any?>? {
        val names = settings.claims
        // Spring reads `iss` as a URL when it is one: its text is what the provider wrote.
        val issuer = claims[names.issuer]?.toString()
        if (issuer != null && issuer in settings.principalIdIssuers) return claims
        val subject = claims[names.subject] as? String
        // An agent signs in through its own issuer only.
        val agent = EolentClaims.PRINCIPAL_TYPE in claims && claims[EolentClaims.PRINCIPAL_TYPE] != "user"
        if (issuer.isNullOrEmpty() || subject.isNullOrEmpty() || agent) return null
        // A token with no tenant claim is a host operator's; one with a tenant claim that is not a UUID fails closed and is
        // never read as a host operator's.
        if (names.tenant !in claims) return operator(issuer, subject, claims)
        val tenant = uuid(claims[names.tenant]) ?: return null
        val principal = principalOf(tenant, issuer, subject, claims) ?: return null
        return claims.filterKeys { it != EolentClaims.SUBJECT && it != PROVIDER_SUBJECT && it != names.subject } +
            mapOf(EolentClaims.SUBJECT to principal.toString(), EolentClaims.TENANT to tenant.toString(), PROVIDER_SUBJECT to subject)
    }

    // A host operator is bound to no tenant: neither the lookup nor the claims name one.
    private fun operator(
        issuer: String,
        subject: String,
        claims: Map<String, Any?>,
    ): Map<String, Any?>? {
        val key = PrincipalCache.key(null, issuer, subject)
        val id =
            cache.get(key)?.let { known -> known.principalId.takeIf { known.maySignIn } ?: return null } ?: run {
                val readAt = cache.version
                val result = host.signIn(issuer, subject)
                result.knownPrincipalId?.let { cache.put(key, PrincipalCache.Known(it, result.principalId != null), readAt) }
                result.principalId ?: return null
            }
        return claims.filterKeys { it != EolentClaims.SUBJECT && it != PROVIDER_SUBJECT && it != settings.claims.subject } +
            mapOf(EolentClaims.SUBJECT to id.toString(), PROVIDER_SUBJECT to subject)
    }

    private fun principalOf(
        tenant: UUID,
        issuer: String,
        subject: String,
        claims: Map<String, Any?>,
    ): UUID? {
        val key = PrincipalCache.key(tenant, issuer, subject)
        cache.get(key)?.let { return it.principalId.takeIf { _ -> it.maySignIn } }
        val readAt = cache.version
        val names = settings.claims
        val signIn =
            SignIn(
                issuer,
                subject,
                claims[names.email] as? String,
                claims[names.emailVerified].let { it == true || (it as? String).equals("true", ignoreCase = true) },
                claims[names.name] as? String,
            )
        val result =
            TenantContext.inTenant(tenant) {
                // A tenant claim is the provider's: a tenant that does not exist gets no users.
                if (tenants.get(tenant) == null) SignInResult.REFUSED else resolver.resolve(signIn)
            }
        result.knownPrincipalId?.let { cache.put(key, PrincipalCache.Known(it, result.principalId != null), readAt) }
        return result.principalId
    }

    private fun uuid(value: Any?): UUID? = (value as? String)?.takeIf { CANONICAL_UUID.matches(it) }?.let(UUID::fromString)

    public companion object {
        /** The claim that keeps the identity provider's own subject of the person. */
        public const val PROVIDER_SUBJECT: String = "idp_sub"

        private val CANONICAL_UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    }
}
