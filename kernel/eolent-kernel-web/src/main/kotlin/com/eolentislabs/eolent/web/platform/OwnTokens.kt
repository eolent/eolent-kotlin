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
 * ([EolentClaims]). An application with several services, or one that needs key rotation, uses an identity provider.
 */
public class OwnTokenIssuer(
    secret: String,
    private val clock: Clock,
    private val lifetime: Duration = Duration.ofHours(1),
) {
    private val key: ByteArray = secret.toByteArray()

    init {
        require(key.size >= MIN_SECRET_BYTES) { "An HS256 key has at least $MIN_SECRET_BYTES bytes." }
    }

    /** A token for [caller]: its id, and its tenant and the user it acts for where it has them. */
    public fun issue(caller: Caller): String {
        val now = clock.instant()
        val claims =
            JWTClaimsSet
                .Builder()
                .subject(caller.id.toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now + lifetime))
                .jwtID(UUID.randomUUID().toString())
                .apply {
                    caller.tenantId?.let { claim(EolentClaims.TENANT, it.toString()) }
                    if (caller.kind == PrincipalKind.AGENT) {
                        claim(EolentClaims.PRINCIPAL_TYPE, "agent")
                        claim(EolentClaims.ON_BEHALF_OF, caller.onBehalfOf.toString())
                    }
                }.build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(MACSigner(key)) }.serialize()
    }

    private companion object {
        const val MIN_SECRET_BYTES = 32
    }
}
