package com.eolentislabs.eolent.identity.api

import org.springframework.mock.env.MockEnvironment
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertFailsWith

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
}
