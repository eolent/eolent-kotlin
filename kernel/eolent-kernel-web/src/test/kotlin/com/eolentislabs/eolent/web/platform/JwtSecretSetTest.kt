package com.eolentislabs.eolent.web.platform

import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotationMetadata
import org.springframework.mock.env.MockEnvironment
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The own-token issuer exists only for a key that is set and not empty, as the token decoder reads it. */
class JwtSecretSetTest {
    private fun matches(secret: String?): Boolean {
        val environment = MockEnvironment().apply { secret?.let { setProperty("eolent.jwt.secret", it) } }
        val context =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ConditionContext::class.java)) { _, method, _ ->
                if (method.name == "getEnvironment") environment else error("not needed: ${method.name}")
            } as ConditionContext
        return JwtSecretSet().matches(context, AnnotationMetadata.introspect(JwtSecretSetTest::class.java))
    }

    @Test
    fun `a set key makes the issuer, an empty or missing one does not`() {
        assertTrue(matches("a test key of at least thirty-two bytes for HS256"))
        assertFalse(matches(""))
        assertFalse(matches("   "))
        assertFalse(matches(null))
    }
}
