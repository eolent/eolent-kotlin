package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.GroupMappingRecorder
import com.eolentislabs.eolent.identity.application.GroupRoles
import com.eolentislabs.eolent.identity.application.HostAccess
import com.eolentislabs.eolent.identity.application.HostGroupRoles
import com.eolentislabs.eolent.identity.application.PrincipalCache
import com.eolentislabs.eolent.identity.application.SignIn
import com.eolentislabs.eolent.identity.application.SignInResolver
import com.eolentislabs.eolent.identity.application.SignInResult
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.web.security.EolentClaims
import com.eolentislabs.eolent.web.security.TokenClaimsMapping
import java.time.Instant
import java.util.UUID

/**
 * Turns the verified token of an identity provider into the claims the kernel reads. The provider's `sub` is its own id
 * of the person, not an Eolent principal id, so it is replaced by the id of the user of the tenant the token's tenant
 * claim names ([SignInResolver]); the provider's subject is kept as [PROVIDER_SUBJECT]. Refused (401): a person with no
 * user or a disabled one, a tenant claim that is not a UUID or names no tenant, and an agent's token. A token with no
 * tenant claim is a host operator's: it becomes the operator registered with its issuer and subject ([HostAccess]), or
 * is refused. A `single` deployment has no host operators: a token with no tenant claim is the built-in tenant's, and a
 * tenant claim that names another tenant is refused. Tokens of an issuer in [IdentityProperties.SignIn.principalIdIssuers]
 * already carry the principal id and pass as they are.
 */
public class IdentitySignIn(
    private val resolver: SignInResolver,
    private val cache: PrincipalCache,
    /** Says which tenants exist in a `multi` deployment; null when nothing does, and then nobody of a tenant signs in. */
    private val tenants: TenantLookup?,
    private val settings: IdentityProperties.SignIn,
    private val host: HostAccess,
    private val tenancy: TenancyOptions,
    private val groupRoles: GroupRoles? = null,
    private val hostGroupRoles: HostGroupRoles? = null,
    /** Counts what tokens carried, for the report of the mapping (hub `spec/permissions.md` section 2); null records nothing. */
    private val recorder: GroupMappingRecorder? = null,
) : TokenClaimsMapping {
    override fun map(claims: Map<String, Any?>): Map<String, Any?>? {
        val names = settings.claims
        // The groups of the token (hub spec/tokens.md section 3): present but not an array of strings is malformed, and a
        // token that carries them for assignments from groups needs its iat and a short life.
        val token = tokenGroups(claims) ?: return null
        record(claims, token)
        // Spring reads `iss` as a URL when it is one: its text is what the provider wrote.
        val issuer = claims[names.issuer]?.toString()
        if (issuer != null && issuer in settings.principalIdIssuers) {
            ownPrincipal(claims)?.let { (tenant, user) -> reconcile(tenant, user, token) }
            return claims
        }
        val subject = claims[names.subject] as? String
        // An agent signs in through its own issuer only.
        if (issuer.isNullOrEmpty() || subject.isNullOrEmpty() || isAgent(claims)) return null
        // In `multi`, a token with no tenant claim is a host operator's.
        if (!tenancy.isSingle && names.tenant !in claims) return operator(issuer, subject, claims, token)
        val tenant = tenancy.tenantOf(claims, names.tenant) ?: return null
        val principal = principalOf(tenant, issuer, subject, claims) ?: return null
        reconcile(tenant, principal, token)
        return claims.filterKeys { it != EolentClaims.SUBJECT && it != PROVIDER_SUBJECT && it != names.subject } +
            mapOf(EolentClaims.SUBJECT to principal.toString(), EolentClaims.TENANT to tenant.toString(), PROVIDER_SUBJECT to subject)
    }

    // A host operator is bound to no tenant: neither the lookup nor the claims name one.
    private fun operator(
        issuer: String,
        subject: String,
        claims: Map<String, Any?>,
        token: TokenGroups,
    ): Map<String, Any?>? {
        val key = PrincipalCache.key(null, issuer, subject)
        val id =
            cache.get(key)?.let { known -> known.principalId.takeIf { known.maySignIn } ?: return null } ?: run {
                val readAt = cache.version
                val result = host.signIn(issuer, subject)
                result.knownPrincipalId?.let { cache.put(key, PrincipalCache.Known(it, result.principalId != null), readAt) }
                result.principalId ?: return null
            }
        reconcileOperator(id, token)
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
                if (tenant != tenancy.builtInTenantId && tenants?.get(tenant) == null) SignInResult.REFUSED else resolver.resolve(signIn)
            }
        result.knownPrincipalId?.let { cache.put(key, PrincipalCache.Known(it, result.principalId != null), readAt) }
        return result.principalId
    }

    // A token of a principal-id issuer names the user itself: a tenant user, not an agent or a host principal.
    private fun ownPrincipal(claims: Map<String, Any?>): Pair<UUID, UUID>? {
        // An agent is never a tenant user, so nothing of its token is reconciled.
        if (isAgent(claims)) return null
        // Another tenant's token is refused by the kernel; nothing of it is reconciled first.
        val tenant = tenancy.tenantOf(claims, EolentClaims.TENANT) ?: return null
        return uuid(claims[EolentClaims.SUBJECT])?.let { tenant to it }
    }

    // Only a token that has the groups claim is reconciled: absent is not empty.
    private fun reconcile(
        tenant: UUID,
        user: UUID,
        token: TokenGroups,
    ) {
        val roles = groupRoles?.takeIf { it.enabled } ?: return
        val groups = token.groups
        val issuedAt = token.issuedAt
        if (groups is Groups.Present && issuedAt != null) {
            TenantContext.inTenant(tenant) { roles.reconcile(user, groups.names, issuedAt) }
        } else {
            log.log(System.Logger.Level.DEBUG, "A token without the groups claim: assignments stay.")
        }
    }

    // A host operator's token gives host roles only (hub spec/permissions.md section 2).
    private fun reconcileOperator(
        id: UUID,
        token: TokenGroups,
    ) {
        val roles = hostGroupRoles?.takeIf { it.enabled } ?: return
        val groups = token.groups
        val issuedAt = token.issuedAt ?: return
        if (groups is Groups.Present) roles.reconcile(id, groups.names, issuedAt)
    }

    // The report of the mapping counts what tokens carried: the groups, or the lack of the claim. An agent's token is never
    // given roles from groups and is left out; so is a token whose groups claim is malformed (it is refused or ignored).
    private fun record(
        claims: Map<String, Any?>,
        token: TokenGroups,
    ) {
        val recorder = recorder ?: return
        if (isAgent(claims)) return
        // With no mapping on, the groups are not read for roles, so they are read here, without refusing the token.
        val on = groupRoles?.enabled == true || hostGroupRoles?.enabled == true
        val groups = if (on) token.groups else groupsOf(claims) ?: return
        when (groups) {
            is Groups.Present -> recorder.recordToken(groups.names)
            Groups.Absent -> recorder.recordToken(null)
        }
    }

    private data class TokenGroups(
        val groups: Groups,
        val issuedAt: Long?,
    )

    // Null when the token is refused, only while assignments from groups are on: groups that are not an array of
    // strings, without an iat or in a token that lives too long. Otherwise the groups decide nothing and are not read.
    private fun tokenGroups(claims: Map<String, Any?>): TokenGroups? {
        val on = groupRoles?.enabled == true || hostGroupRoles?.enabled == true
        if (!on) return TokenGroups(Groups.Absent, null)
        val groups = groupsOf(claims) ?: return null
        if (groups !is Groups.Present) return TokenGroups(groups, null)
        return issuedAt(claims)?.let { TokenGroups(groups, it) }
    }

    private sealed interface Groups {
        data object Absent : Groups

        data class Present(
            val names: List<String>,
        ) : Groups
    }

    private fun groupsOf(claims: Map<String, Any?>): Groups? {
        val name = settings.claims.groups
        if (name !in claims) return Groups.Absent
        val value = claims[name] as? Collection<*> ?: return null
        return if (value.all { it is String }) Groups.Present(value.map { it as String }) else null
    }

    // The iat of a token that carries groups, in seconds; null (refused) when it has none or lives too long.
    private fun issuedAt(claims: Map<String, Any?>): Long? {
        val issued = seconds(claims[IAT]) ?: return null
        val expires = seconds(claims[EXP]) ?: return null
        return issued.takeIf { expires - it <= settings.groupRoles.maxTokenLifetime.seconds }
    }

    private fun seconds(value: Any?): Long? =
        when (value) {
            is Instant -> value.epochSecond
            is Number -> value.toLong()
            else -> null
        }

    private val log: System.Logger = System.getLogger(IdentitySignIn::class.java.name)

    public companion object {
        /** The claim that keeps the identity provider's own subject of the person. */
        public const val PROVIDER_SUBJECT: String = "idp_sub"

        private const val IAT = "iat"
        private const val EXP = "exp"
    }
}

private val CANONICAL_UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

private fun uuid(value: Any?): UUID? = (value as? String)?.takeIf { CANONICAL_UUID.matches(it) }?.let(UUID::fromString)

// Anything but an absent `principal_type` or `user`.
private fun isAgent(claims: Map<String, Any?>): Boolean =
    EolentClaims.PRINCIPAL_TYPE in claims && claims[EolentClaims.PRINCIPAL_TYPE] != "user"

// The tenant a person signs in to. A claim that is not a UUID fails closed, and is never read as a host operator's.
// In `single`, only an absent claim means the built-in tenant, and no other tenant exists.
private fun TenancyOptions.tenantOf(
    claims: Map<String, Any?>,
    name: String,
): UUID? {
    if (name !in claims) return builtInTenantId
    return uuid(claims[name])?.takeIf { builtInTenantId == null || it == builtInTenantId }
}
