package com.eolentislabs.eolent.jobs.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.jobs.application.HolidayStore
import com.eolentislabs.eolent.jobs.domain.Holiday
import com.eolentislabs.eolent.kernel.jobs.HolidayKind
import com.eolentislabs.eolent.kernel.jobs.HolidayOverrides
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The holiday overrides (`eolent_job_holiday`). The operations work in the current tenant, whose condition every
 * statement adds itself (plain JDBC is not confined by Hibernate). The scheduler reads them through [HolidayOverrides]
 * for the tenant of each occurrence, from a short cache of [cacheDuration] per tenant (other instances see a change within it),
 * which [changed] clears after the change committed. Each entry carries the tenant's generation from before its read, and
 * [changed] moves the generation on, so an entry read before the commit and written after [changed] is never served.
 */
public class JdbcHolidayStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val clock: Clock = Clock.systemUTC(),
    private val cacheDuration: Duration = Duration.ofSeconds(DEFAULT_CACHE_SECONDS),
) : HolidayStore,
    HolidayOverrides {
    private class Cached(
        val generation: Long,
        val expires: Instant,
        val days: Map<Pair<String, LocalDate>, HolidayKind>,
    )

    private val cache = ConcurrentHashMap<UUID, Cached>()
    private val generations = ConcurrentHashMap<UUID, AtomicLong>()

    private fun generation(tenantId: UUID): AtomicLong = generations.computeIfAbsent(tenantId) { AtomicLong() }

    override fun list(): List<Holiday> = byTenant(TenantContext.requireTenantId())

    override fun add(holiday: Holiday) {
        val tenantId = TenantContext.requireTenantId()
        require(holiday.tenantId == tenantId) { "A holiday override is added in its own tenant." }
        jdbc
            .sql("insert into eolent_job_holiday (id, tenant_id, holiday_date, calendar, kind, created_at) values (?, ?, ?, ?, ?, ?)")
            .args(
                vendor.uuid(holiday.id),
                vendor.uuid(tenantId),
                holiday.date,
                holiday.calendar,
                holiday.kind.name.lowercase(),
                vendor.instant(holiday.createdAt),
            ).update()
    }

    override fun get(id: UUID): Holiday? =
        jdbc
            .sql("$SELECT where id = ? and tenant_id = ?")
            .args(vendor.uuid(id), vendor.uuid(TenantContext.requireTenantId()))
            .query { rs, row -> holiday(rs, row) }
            .optional()
            .orElse(null)

    override fun remove(id: UUID): Boolean {
        val tenantId = TenantContext.requireTenantId()
        val removed =
            jdbc
                .sql(
                    "delete from eolent_job_holiday where id = ? and tenant_id = ?",
                ).args(vendor.uuid(id), vendor.uuid(tenantId))
                .update()
        return removed == 1
    }

    override fun find(
        tenantId: UUID,
        calendar: String,
        date: LocalDate,
    ): HolidayKind? {
        val now = clock.instant()
        val generation = generation(tenantId).get()
        val cached =
            cache[tenantId]?.takeIf { it.expires > now && it.generation == generation }
                ?: Cached(generation, now + cacheDuration, byTenant(tenantId).associate { (it.calendar to it.date) to it.kind })
                    .also { cache[tenantId] = it }
        return cached.days[calendar to date]
    }

    override fun changed(tenantId: UUID) {
        generation(tenantId).incrementAndGet()
        cache.remove(tenantId)
    }

    private fun byTenant(tenantId: UUID): List<Holiday> =
        jdbc
            .sql("$SELECT where tenant_id = ? order by holiday_date, calendar, id")
            .args(vendor.uuid(tenantId))
            .query { rs, row -> holiday(rs, row) }
            .list()

    private fun holiday(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Holiday =
        Holiday(
            id = checkNotNull(vendor.uuid(rs, "id")),
            tenantId = checkNotNull(vendor.uuid(rs, "tenant_id")),
            date = rs.getObject("holiday_date", LocalDate::class.java),
            calendar = rs.getString("calendar"),
            kind = HolidayKind.valueOf(rs.getString("kind").uppercase()),
            createdAt = checkNotNull(vendor.instant(rs, "created_at")),
        )

    private companion object {
        const val SELECT = "select id, tenant_id, holiday_date, calendar, kind, created_at from eolent_job_holiday"
        const val DEFAULT_CACHE_SECONDS = 5L
    }
}
