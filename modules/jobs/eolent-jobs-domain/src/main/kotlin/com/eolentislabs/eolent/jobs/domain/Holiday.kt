package com.eolentislabs.eolent.jobs.domain

import com.eolentislabs.eolent.kernel.jobs.HolidayKind
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant's override of a working-day calendar (hub `spec/jobs.md` section 6): on [date], [calendar] has a holiday
 * ([HolidayKind.ADD]) or a working day ([HolidayKind.REMOVE]) for the runs of `perTenant` and `boundTenant` jobs.
 */
public data class Holiday(
    val id: UUID,
    val tenantId: UUID,
    val date: LocalDate,
    val calendar: String,
    val kind: HolidayKind,
    val createdAt: Instant,
)
