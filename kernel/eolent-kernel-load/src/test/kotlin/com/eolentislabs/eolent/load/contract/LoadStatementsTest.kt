package com.eolentislabs.eolent.load.contract

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

// What the test application's create of an invoice sends: its customer read, the invoice inserted, the customer updated.
private const val OF_THE_APPLICATION = 3

/** The load's own statements are per batch, not per row, so that a large load does not wait for its database. */
class LoadStatementsTest : LoadHarness() {
    @Test
    fun `a row costs the statements of its create and no more`() {
        val host = host(extra = listOf(CountingStatements::class.java))
        write("clients", clients(100))
        write("bills", bills(1000))
        Statements.reset()

        val result = run(host, batchSize = 100)

        val rows = result.entries.sumOf { it.created }
        assertThat(rows).isEqualTo(1100)
        // A savepoint, a read-back or a map row for each row would each add one a row.
        assertThat(Statements.roundTrips)
            .describedAs(Statements.byKind().toString())
            .isLessThan(rows * OF_THE_APPLICATION + rows / 4)
        // The load's own tables, as often as there are batches.
        val own = Statements.byKind().filter { "eolent_load" in it.first }.sumOf { it.second }
        assertThat(own).describedAs(Statements.byKind().toString()).isLessThan(rows / 10)
    }
}
