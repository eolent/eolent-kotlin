package com.eolentislabs.eolent.identity.api

import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.mock.env.MockEnvironment
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The settings of sign-in are checked at startup whichever mapping of tokens the host uses. */
class SignInSettingsTest {
    private fun check(
        signIn: IdentityProperties.SignIn,
        vararg profiles: String,
    ) = IdentitySignInConfiguration()
        .eolentIdentitySignInCheck(IdentityProperties(signIn = signIn), MockEnvironment().apply { setActiveProfiles(*profiles) })
        .afterPropertiesSet()

    @Test
    fun `principal-id issuers are refused under a production profile, and wrong limits anywhere`() {
        val own = IdentityProperties.SignIn(principalIdIssuers = listOf("urn:eolent:own-token-issuer"))
        check(own)
        check(own, "dev")
        assertFailsWith<IllegalStateException> { check(own, "production") }
        assertFailsWith<IllegalStateException> { check(own, "prod") }
        assertFailsWith<IllegalStateException> { check(IdentityProperties.SignIn(principalCacheDuration = Duration.ofSeconds(61))) }
        assertFailsWith<IllegalStateException> { check(IdentityProperties.SignIn(autoProvisionLimitPerMinute = 0)) }
    }

    @Test
    fun `a seed entry without its required settings fails with a message that names them`() {
        fun bind(vararg pairs: Pair<String, String>) =
            org.springframework.boot.context.properties.bind
                .Binder(
                    org.springframework.boot.context.properties.source
                        .MapConfigurationPropertySource(pairs.toMap()),
                ).bind("eolent.identity", IdentityProperties::class.java)

        val host =
            assertFailsWith<BindException> {
                bind("eolent.identity.host-seed[0].issuer" to "x")
            }
        assertTrue(
            generateSequence<Throwable>(host) { it.cause }.any { "principal-id" in it.message.orEmpty() },
            host.toString(),
        )
        val user =
            assertFailsWith<BindException> {
                bind("eolent.identity.seed[0].email" to "a@b.example")
            }
        assertTrue(
            generateSequence<Throwable>(user) { it.cause }.any {
                "missing: tenant-id, principal-id" in
                    it.message.orEmpty()
            },
            user.toString(),
        )
    }
}
