package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A store no test calls except [answers]: anything else is a test error. */
private inline fun <reified T : Any> store(answers: Map<String, Any?> = emptyMap()): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        if (method.name in answers) answers[method.name] else error("${T::class.simpleName}.${method.name} is not used here")
    } as T

/** A unit of work whose every run loses a race with [failure]. */
private class LosingUnitOfWork(
    private val failure: () -> RuntimeException,
) : UnitOfWork {
    var runs = 0

    override fun <T> run(work: (Outbox) -> T): T {
        runs++
        throw failure()
    }

    override fun <T> runSerializable(work: (Outbox) -> T): T = run(work)

    override fun <T> runRetryingConflicts(work: (Outbox) -> T): T = run(work)
}

class SignInResolverTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC)
    private val signIn = SignIn("https://idp.example", "ann", "ann@alpha.example", emailVerified = true)

    private fun user(status: PrincipalStatus): Principal {
        val now = clock.instant()
        return Principal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "ann@alpha.example",
            null,
            status,
            Principal.SOURCE_INVITED,
            signIn.issuer,
            signIn.subject,
            now,
            now,
            now,
            "v1",
        )
    }

    private fun resolver(
        unitOfWork: UnitOfWork,
        bound: Principal?,
    ): SignInResolver {
        val stores = IdentityStores(store(), store(), store(), store(mapOf("findBySubject" to bound)), store())
        val rules = UserRules(stores, RoleQueries(stores, PermissionCatalog(emptyList())), clock)
        return SignInResolver(stores, unitOfWork, { UUID.randomUUID() }, rules, SignInSettings(), AutoProvisionLimiter(1, clock))
    }

    @Test
    fun `a person whose every attempt loses a race is the user the winner bound, not refused`() {
        val unitOfWork = LosingUnitOfWork { ConcurrencyConflictException() }
        val winner = user(PrincipalStatus.ACTIVE)
        assertEquals(SignInResult(winner.id), resolver(unitOfWork, winner).resolve(signIn))
        assertEquals(3, unitOfWork.runs)
        val lostOnAddress = LosingUnitOfWork { UniqueViolationException(PrincipalStore.EMAIL_CONSTRAINT) }
        assertEquals(SignInResult(winner.id), resolver(lostOnAddress, winner).resolve(signIn))
    }

    @Test
    fun `after the races, a disabled winner and nobody at all are still refused`() {
        val disabled = user(PrincipalStatus.DISABLED)
        assertEquals(
            SignInResult(null, disabled.id),
            resolver(LosingUnitOfWork { ConcurrencyConflictException() }, disabled).resolve(signIn),
        )
        assertEquals(SignInResult.REFUSED, resolver(LosingUnitOfWork { ConcurrencyConflictException() }, null).resolve(signIn))
    }

    @Test
    fun `a unique violation that is not a race of sign-in is not swallowed`() {
        val other = LosingUnitOfWork { UniqueViolationException("uq_something_else") }
        assertFailsWith<UniqueViolationException> { resolver(other, null).resolve(signIn) }
        assertEquals(1, other.runs)
    }

    @Test
    fun `the limiter counts a tenant per minute and forgets past minutes`() {
        var now = Instant.parse("2026-12-03T10:00:00Z")
        val ticking =
            object : Clock() {
                override fun getZone() = ZoneOffset.UTC

                override fun withZone(zone: java.time.ZoneId?) = this

                override fun instant() = now
            }
        val limiter = AutoProvisionLimiter(2, ticking)
        val tenant = UUID.randomUUID()
        assertEquals(listOf(true, true, false), List(3) { limiter.tryAcquire(tenant) })
        now = now.plusSeconds(60)
        assertEquals(true, limiter.tryAcquire(tenant))
    }
}
