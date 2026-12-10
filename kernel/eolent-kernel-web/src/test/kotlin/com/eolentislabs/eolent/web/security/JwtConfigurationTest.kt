package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.web.EolentProperties
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JwtConfigurationTest {
    private val secret = "a test key of at least thirty-two bytes for HS256"

    @Test
    fun `one key source is configured at most, and none refuses every token`() {
        assertNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt()))
        assertNotNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(secret = secret)))
        assertFailsWith<IllegalArgumentException> {
            EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(jwkSetUri = "https://idp.example/keys", secret = secret))
        }
        assertFailsWith<IllegalArgumentException> { EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(secret = "short")) }
    }

    @Test
    fun `an empty setting counts as unset, as an environment file leaves it`() {
        assertNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(issuerUri = "", jwkSetUri = " ", audience = "")))
        assertNotNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(issuerUri = "", secret = secret, audience = "")))
    }

    @Test
    fun `an empty audience next to an identity provider stops the start instead of accepting every audience`() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(issuerUri = "https://idp.example", audience = " "))
            }
        assertTrue(failure.message!!.contains("eolent.jwt.audience is empty"))
    }

    @Test
    fun `the shared key never appears in the configuration's text`() {
        val text = EolentProperties.Jwt(secret = secret).toString()
        assertFalse(secret in text, text)
        assertTrue("****" in text, text)
    }
}

class AudienceTest {
    private val secret = "a test key of at least thirty-two bytes for HS256"

    private fun token(audience: String?): String {
        val claims =
            com.nimbusds.jwt.JWTClaimsSet
                .Builder()
                .subject("5f7b9d13-4c6e-4a8f-9bad-2e3f40516273")
                .expirationTime(java.util.Date(System.currentTimeMillis() + 300_000))
                .apply { audience?.let { audience(it) } }
                .build()
        return com.nimbusds.jwt
            .SignedJWT(com.nimbusds.jose.JWSHeader(com.nimbusds.jose.JWSAlgorithm.HS256), claims)
            .apply {
                sign(
                    com.nimbusds.jose.crypto
                        .MACSigner(secret.toByteArray()),
                )
            }.serialize()
    }

    @Test
    fun `with an audience configured, a token without aud or for another audience is refused, not a failure`() {
        val authenticator =
            JwtBearerAuthenticator(
                assertNotNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(secret = secret, audience = "eolent"))),
                TenancyOptions(),
            )
        assertNotNull(authenticator.authenticate(token("eolent")))
        assertNull(authenticator.authenticate(token(null)))
        assertNull(authenticator.authenticate(token("other")))
    }
}

class TokenClaimsMappingTest {
    private val secret = "a test key of at least thirty-two bytes for HS256"
    private val decoder = assertNotNull(EolentSecurityAutoConfiguration.jwtDecoder(EolentProperties.Jwt(secret = secret)))
    private val principal = "5f7b9d13-4c6e-4a8f-9bad-2e3f40516273"

    private val token: String =
        com.nimbusds.jwt
            .SignedJWT(
                com.nimbusds.jose.JWSHeader(com.nimbusds.jose.JWSAlgorithm.HS256),
                com.nimbusds.jwt.JWTClaimsSet
                    .Builder()
                    .subject("the provider's own id")
                    .expirationTime(java.util.Date(System.currentTimeMillis() + 300_000))
                    .build(),
            ).apply {
                sign(
                    com.nimbusds.jose.crypto
                        .MACSigner(secret.toByteArray()),
                )
            }.serialize()

    @Test
    fun `the mapping decides the principal, refuses with null, and a failure of its own is not a refusal`() {
        assertNull(JwtBearerAuthenticator(decoder, TenancyOptions()).authenticate(token), "a subject that is not a UUID is nobody")
        val mapped = JwtBearerAuthenticator(decoder, TenancyOptions()) { it + (EolentClaims.SUBJECT to principal) }.authenticate(token)
        assertTrue(mapped?.id.toString() == principal, mapped.toString())
        assertNull(JwtBearerAuthenticator(decoder, TenancyOptions()) { null }.authenticate(token))
        assertFailsWith<IllegalStateException> {
            JwtBearerAuthenticator(
                decoder,
                TenancyOptions(),
            ) { error("database down") }.authenticate(token)
        }
        assertNull(JwtBearerAuthenticator(decoder, TenancyOptions()) { error("never called") }.authenticate("not a token"))
    }
}
