package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EolentClaimsTest {
    private val id = UUID.randomUUID()
    private val tenant = UUID.randomUUID()
    private val user = UUID.randomUUID()

    private fun claims(vararg pairs: Pair<String, Any?>) = mapOf("sub" to id.toString(), *pairs)

    @Test
    fun `the claims give a user, an agent or a host principal`() {
        assertEquals(Caller(PrincipalKind.USER, id, tenant), EolentClaims.callerOf(claims("tenant_id" to tenant.toString())))
        assertEquals(
            Caller(PrincipalKind.USER, id, tenant),
            EolentClaims.callerOf(claims("tenant_id" to tenant.toString(), "principal_type" to "user")),
        )
        assertEquals(
            Caller(PrincipalKind.AGENT, id, tenant, user),
            EolentClaims.callerOf(claims("tenant_id" to tenant.toString(), "principal_type" to "agent", "on_behalf_of" to user.toString())),
        )
        assertEquals(Caller(PrincipalKind.HOST, id), EolentClaims.callerOf(claims()))
    }

    @Test
    fun `a token that is not a valid principal is refused, never read with less privilege checking`() {
        assertNull(EolentClaims.callerOf(claims("principal_type" to "user")), "a user token without a tenant is not a host principal")
        assertNull(EolentClaims.callerOf(claims("principal_type" to "agent", "on_behalf_of" to user.toString())))
        assertNull(EolentClaims.callerOf(claims("tenant_id" to tenant.toString(), "principal_type" to "agent")))
        assertNull(EolentClaims.callerOf(claims("tenant_id" to "alpha")))
        assertNull(EolentClaims.callerOf(claims("tenant_id" to null)), "a tenant_id that is present but null is not a host principal")
        assertNull(EolentClaims.callerOf(claims("principal_type" to null)), "a principal_type that is present but null is refused")
        assertNull(EolentClaims.callerOf(claims("principal_type" to "robot")))
        assertNull(EolentClaims.callerOf(mapOf("sub" to "not-a-uuid")))
    }
}
