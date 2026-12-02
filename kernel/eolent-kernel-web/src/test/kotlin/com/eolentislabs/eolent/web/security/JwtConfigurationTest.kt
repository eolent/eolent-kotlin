package com.eolentislabs.eolent.web.security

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
    fun `the shared key never appears in the configuration's text`() {
        val text = EolentProperties.Jwt(secret = secret).toString()
        assertFalse(secret in text, text)
        assertTrue("****" in text, text)
    }
}
