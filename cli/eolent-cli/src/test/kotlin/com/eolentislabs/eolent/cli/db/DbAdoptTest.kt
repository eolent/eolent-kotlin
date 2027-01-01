package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.Args
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `eolent db adopt` before it reaches a database: nothing to run asks for no connection string. */
class DbAdoptTest {
    @TempDir
    lateinit var folder: Path

    private var asked = 0

    @BeforeTest
    fun report() {
        report("postgresql")
    }

    private fun report(database: String) {
        folder.resolve("import").createDirectories()
        folder
            .resolve("import/Shop.import.json")
            .writeText(ReportJson.write(ImportReport(module = "Shop", database = database, schema = "shop")))
    }

    private fun run(vararg words: String): Report {
        val hosting =
            HostingEnvironment(
                variable = { null },
                readSecret = {
                    asked++
                    null
                },
                ask = { null },
            )
        return DbAdopt(Args.parse(listOf("db", "adopt", "--module", "Shop") + words), folder, hosting).run()
    }

    @Test
    fun `a script without a statement asks for no connection string`() {
        folder.resolve("import/Shop.adopt.postgresql.sql").writeText("-- nothing to add\n")

        for (words in listOf(emptyList(), listOf("--apply"), listOf("--dry-run"))) {
            val report = run(*words.toTypedArray())

            assertTrue(report.ok, report.error)
            assertEquals("skipped", report.steps.single().status)
        }
        assertEquals(0, asked)
    }

    @Test
    fun `a missing script or MySQL driver asks for no connection string`() {
        assertFalse(run().ok)
        assertFalse(run("--rollback").ok)

        report("mysql")
        folder.resolve("import/Shop.adopt.mysql.sql").writeText("-- step 1: a column\nSELECT 1;\n")
        assertFalse(run().ok)

        assertEquals(0, asked)
    }

    @Test
    fun `a wrong command line asks for no connection string`() {
        assertFalse(run("--unknown").ok)

        assertEquals(0, asked)
    }
}
