package com.eolentislabs.eolent.data

import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A commit that failed: what says for certain that nothing was committed, and what leaves it unknown. */
class RefusedCommitTest {
    private fun refused(
        state: String?,
        code: Int = 0,
    ) = SqlVendor.isRefusedCommit(IllegalStateException(SQLException("x", state, code)))

    @Test
    fun `a lost race, a broken constraint and an error of a trigger are certain`() {
        listOf("40001", "40P01", "23505", "23503", "P0001").forEach { assertTrue(refused(it), it) }
        assertTrue(refused("40001", 1213))
    }

    @Test
    fun `a lost connection and an error without a known state are not`() {
        listOf("08006", "08S01", "08007", "40003", "57P01", "HY000", null).forEach { assertFalse(refused(it), "$it") }
    }
}
