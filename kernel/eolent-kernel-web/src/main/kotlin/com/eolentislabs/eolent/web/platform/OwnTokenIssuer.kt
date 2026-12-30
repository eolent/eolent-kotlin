package com.eolentislabs.eolent.web.platform

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.security.EolentClaims
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Clock
import java.time.Duration
import java.util.Date
import java.util.UUID

/**
 * Signs access tokens with this application's own HS256 key, the one `eolent.jwt.secret` verifies: for an application
 * that signs its users in itself, and for development and conformance runs. It writes the claims the kernel reads
 * ([EolentClaims]), and [issuer] as `iss`, so a mapping of tokens ([com.eolentislabs.eolent.web.security.TokenClaimsMapping])
 * can tell them from an identity provider's. An application with several services, or one that needs key rotation, uses
 * an identity provider. With an [audience] (`eolent.jwt.audience`), every token names it as `aud`, as the host then
 * requires of every token.
 */
public class OwnTokenIssuer(
    secret: String,
    private val clock: Clock,
    private val lifetime: Duration = Duration.ofHours(1),
    private val issuer: String = ISSUER,
    private val audience: String? = null,
) {
    private val key: ByteArray = secret.toByteArray()

    init {
        require(key.size >= MIN_SECRET_BYTES) { "An HS256 key has at least $MIN_SECRET_BYTES bytes." }
    }

    /**
     * A token for [caller]: its id, and its tenant and the user it acts for where it has them. With [tenantClaim] off the
     * token has no `tenant_id`, as the token of a person of a `single` deployment (hub ADR 0017) has none.
     */
    @JvmOverloads
    public fun issue(
        caller: Caller,
        tenantClaim: Boolean = true,
    ): String = sign(caller, tenantClaim, null, false)

    /**
     * As [issue], for a person the application signs in itself and the identity module knows as a person of an issuer
     * (this one): [email] is the address of the account and [emailVerified] whether the application verified that the
     * person holds it (hub `spec/tokens.md`). Only a verified address accepts an invitation, so pass true only after the
     * person proved it, for example by following a link sent to it: otherwise anybody could take an invitation by
     * registering its address. The caller's id is the account's id, which must never be given to another person.
     */
    public fun issue(
        caller: Caller,
        tenantClaim: Boolean,
        email: String,
        emailVerified: Boolean,
    ): String {
        require(caller.kind != PrincipalKind.AGENT) { "An agent has no e-mail address." }
        require(email.isNotBlank()) { "The e-mail address of an account is not empty." }
        return sign(caller, tenantClaim, email, emailVerified)
    }

    private fun sign(
        caller: Caller,
        tenantClaim: Boolean,
        email: String?,
        emailVerified: Boolean,
    ): String {
        val now = clock.instant()
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(issuer)
                .subject(caller.id.toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now + lifetime))
                .jwtID(UUID.randomUUID().toString())
                .apply {
                    audience?.let { audience(it) }
                    caller.tenantId?.takeIf { tenantClaim }?.let { claim(EolentClaims.TENANT, it.toString()) }
                    if (caller.kind == PrincipalKind.AGENT) {
                        claim(EolentClaims.PRINCIPAL_TYPE, "agent")
                        claim(EolentClaims.ON_BEHALF_OF, caller.onBehalfOf.toString())
                    }
                    email?.let {
                        claim(EMAIL, it)
                        claim(EMAIL_VERIFIED, emailVerified)
                    }
                }.build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(key)) }.serialize()
    }

    public companion object {
        /** The issuer of the tokens unless another is given: they carry the principal id as `sub`. */
        public const val ISSUER: String = "urn:eolent:own-token-issuer"
        private const val MIN_SECRET_BYTES = 32

        // The default claim names of hub spec/tokens.md, which the identity module reads unless a deployment renames them.
        private const val EMAIL = "email"
        private const val EMAIL_VERIFIED = "email_verified"
    }
}
