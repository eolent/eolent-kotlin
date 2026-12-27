package com.eolentislabs.eolent.jobs.api

import kotlin.test.Test
import kotlin.test.assertEquals

/** The setting Jobs.SoftDelete.RetentionDays as the purge reads it. */
class RetentionDaysTest {
    @Test
    fun `no setting is the default of thirty days, a setting is used, and a negative one means purge at once`() {
        assertEquals(30, retentionDays { null })
        assertEquals(7, retentionDays { 7 })
        assertEquals(0, retentionDays { 0 })
        assertEquals(0, retentionDays { -5 })
    }
}
