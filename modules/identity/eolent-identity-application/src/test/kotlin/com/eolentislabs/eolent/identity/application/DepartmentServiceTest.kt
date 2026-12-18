package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Department
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private inline fun <reified T : Any> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("${T::class.simpleName}.${method.name} is not used here")
    } as T

/** A unit of work whose every run fails with [failure], as a lost race on a unique index does. */
private class FailingUnitOfWork(
    private val failure: () -> RuntimeException,
) : UnitOfWork {
    override fun <T> run(work: (Outbox) -> T): T = throw failure()

    override fun <T> runSerializable(work: (Outbox) -> T): T = run(work)

    override fun <T> runRetryingConflicts(work: (Outbox) -> T): T = run(work)
}

private class MovingClock(
    var now: Instant = Instant.parse("2026-12-18T10:00:00Z"),
) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?): Clock = this

    override fun instant(): Instant = now
}

/** A store that answers the departments of a person and counts how often it is asked. */
private class CountingStore(
    private val active: Set<UUID>,
) : DepartmentMemberStore by unused<DepartmentMemberStore>() {
    var asked = 0

    override fun activeDepartmentsOf(userId: UUID): List<Department> {
        asked++
        val now = Instant.EPOCH
        return active.map { Department(it, TENANT, "d", true, now, now, "v") }
    }
}

private val TENANT = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")

class DepartmentServiceTest {
    private val clock = MovingClock()

    private fun service(unitOfWork: UnitOfWork) =
        DepartmentService(
            unused(),
            unused(),
            IdentityStores(unused(), unused(), unused(), unused(), unused()),
            unitOfWork,
            { UUID.randomUUID() },
            clock,
            DepartmentMembershipCache(clock),
        )

    @Test
    fun `a name that is blank or too long is refused before anything is read`() {
        val service = service(unused())
        assertFailsWith<ValidationException> { service.create(null) }
        assertFailsWith<ValidationException> { service.create("   ") }
        assertFailsWith<ValidationException> { service.create("x".repeat(Department.NAME_LENGTH + 1)) }
    }

    @Test
    fun `the unique index that decides a race on a name is a name taken, not a server error`() {
        val service = service(FailingUnitOfWork { UniqueViolationException(DepartmentStore.NAME_CONSTRAINT) })
        val taken = assertFailsWith<ModuleException> { service.create(" Sales ") }
        assertEquals(DepartmentService.NAME_TAKEN, taken.type)
        assertEquals("Sales", taken.arguments["name"])
    }

    @Test
    fun `a membership made by a concurrent request is left as it is`() {
        service(FailingUnitOfWork { UniqueViolationException("pk_member") }).addMember(UUID.randomUUID(), UUID.randomUUID())
    }

    @Test
    fun `a department name is compared trimmed and ignoring case`() {
        assertEquals("sales team", Department.normalize("  Sales TEAM "))
    }

    @Test
    fun `the departments of a person are kept for at most 30 seconds and a change drops them at once`() {
        val store = CountingStore(setOf(UUID.randomUUID()))
        val cache = DepartmentMembershipCache(clock)
        val membership = IdentityDepartmentMembership(store, cache, unused())
        val user = UUID.randomUUID()
        TenantContext.inTenant(TENANT) {
            val first = membership.departmentsOf(user)
            assertEquals(first, membership.departmentsOf(user))
            assertEquals(1, store.asked)
            clock.now = clock.now.plus(Duration.ofSeconds(29))
            membership.departmentsOf(user)
            assertEquals(1, store.asked)
            clock.now = clock.now.plus(Duration.ofSeconds(2))
            membership.departmentsOf(user)
            assertEquals(2, store.asked)
            cache.clear()
            membership.departmentsOf(user)
            assertEquals(3, store.asked)
        }
    }

    @Test
    fun `a read that began before a change does not store its answer after the change cleared the cache`() {
        val cache = DepartmentMembershipCache(clock)
        val user = UUID.randomUUID()
        val began = cache.generation()
        cache.clear()
        cache.put(TENANT, user, setOf(UUID.randomUUID()), began)
        assertNull(cache.get(TENANT, user))
        cache.put(TENANT, user, setOf(UUID.randomUUID()), cache.generation())
        assertTrue(cache.get(TENANT, user)!!.isNotEmpty())
    }

    @Test
    fun `the cache keeps tenants and people apart`() {
        val cache = DepartmentMembershipCache(clock)
        val user = UUID.randomUUID()
        cache.put(TENANT, user, setOf(UUID.randomUUID()), cache.generation())
        assertNull(cache.get(UUID.randomUUID(), user))
        assertNull(cache.get(TENANT, UUID.randomUUID()))
        assertTrue(cache.get(TENANT, user)!!.isNotEmpty())
    }
}
