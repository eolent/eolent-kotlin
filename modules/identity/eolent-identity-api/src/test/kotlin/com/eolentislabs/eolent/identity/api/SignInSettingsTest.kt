package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.web.EolentProperties
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.mock.env.MockEnvironment
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The settings of sign-in are checked at startup whichever mapping of tokens the host uses. */
class SignInSettingsTest {
    private fun check(
        signIn: IdentityProperties.SignIn,
        vararg profiles: String,
    ) = IdentitySignInConfiguration()
        .eolentIdentitySignInCheck(
            IdentityProperties(signIn = signIn),
            MockEnvironment().apply { setActiveProfiles(*profiles) },
            org.springframework.beans.factory.support
                .StaticListableBeanFactory()
                .getBeanProvider(com.eolentislabs.eolent.web.EolentProperties::class.java),
            org.springframework.beans.factory.support
                .StaticListableBeanFactory()
                .getBeanProvider(java.time.Clock::class.java),
        ).afterPropertiesSet()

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
                "missing: principal-id" in
                    it.message.orEmpty()
            },
            user.toString(),
        )
    }

    private val now = Instant.parse("2026-12-19T10:00:00Z")

    private fun former(
        issuer: String? = "https://old.example",
        until: Instant? = now.plus(Duration.ofDays(30)),
        vararg administrators: String,
    ) = IdentityProperties.SignIn(
        formerIssuer = IdentityProperties.FormerIssuerSettings(issuer, until, administrators.toList()),
    )

    private fun problems(
        signIn: IdentityProperties.SignIn,
        jwt: EolentProperties.Jwt = EolentProperties.Jwt(issuerUri = "https://new.example"),
    ) = IdentitySignInConfiguration.problems(signIn, false, jwt, now)

    @Test
    fun `the former issuer is checked at startup - the pair, 90 days, the configured issuer, a key set without an issuer`() {
        assertEquals(emptyList(), problems(former()))
        assertEquals(emptyList(), problems(IdentityProperties.SignIn()), "nothing set")
        assertEquals(emptyList(), problems(former(until = now.plus(Duration.ofDays(90)))), "90 days exactly")
        assertEquals(emptyList(), problems(former(issuer = "  ", until = null)), "an empty setting counts as unset")
        assertEquals(1, problems(former(issuer = null)).size, "an end date alone")
        assertEquals(1, problems(former(until = null)).size, "an issuer alone")
        val far = problems(former(until = now.plus(Duration.ofDays(90)).plusSeconds(1)))
        assertTrue(far.single().contains("90 days"), far.toString())
        val same = problems(former(issuer = "https://new.example"))
        assertTrue(same.single().contains("issuer-uri"), same.toString())
        val keys = problems(former(), EolentProperties.Jwt(jwkSetUri = "https://keys.example/jwks"))
        assertTrue(keys.single().contains("issuer-uri"), keys.toString())
        assertEquals(
            emptyList(),
            problems(former(), EolentProperties.Jwt(issuerUri = "https://new.example", jwkSetUri = "https://k.example")),
        )
        assertFailsWith<IllegalStateException> { check(former(until = null)) }
    }

    @Test
    fun `the host starts with a warning when the end date has passed or no administrator is listed`() {
        fun warnings(signIn: IdentityProperties.SignIn) = IdentitySignInConfiguration.warnings(signIn.formerIssuer, now)
        assertEquals(emptyList(), warnings(IdentityProperties.SignIn()))
        assertEquals(emptyList(), warnings(former(administrators = arrayOf("boss@alpha.example"))))
        assertTrue(warnings(former()).single().contains("administrators"))
        val passed = warnings(former(until = now.minusSeconds(1), administrators = arrayOf("boss@alpha.example")))
        assertTrue(passed.single().contains("until has passed"), passed.toString())
        assertEquals(emptyList(), problems(former(until = now.minusSeconds(1))), "a passed end date is no error")
    }
}
