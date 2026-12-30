package com.eolentislabs.eolent.cli.db

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The parts of `eolent db import` that need no database. */
class DbImportTextTest {
    @TempDir
    lateinit var folder: Path

    @Test
    fun `a plural table name becomes the singular, as in the NET tool`() {
        mapOf(
            "warehouses" to "warehouse",
            "houses" to "house",
            "causes" to "cause",
            "statuses" to "status",
            "buses" to "bus",
            "addresses" to "address",
            "boxes" to "box",
            "branches" to "branch",
            "companies" to "company",
            "invoices" to "invoice",
            "status" to "status",
            "basis" to "basis",
        ).forEach { (plural, singular) -> assertEquals(singular, Naming.singular(plural)) }
    }

    // The files that eolent-dotnet wrote, read and written again: the same bytes, the escapes included.
    @Test
    fun `a report of the NET tool is read and written back byte for byte`() {
        listOf("shop", "django", "answered", "described", "catalog", "earlier", "edge").forEach { name ->
            val json = resource("dotnet/$name.import.json")

            assertEquals(json, ReportJson.write(ReportJson.read(json, name)), name)
        }
    }

    @Test
    fun `text is escaped as System Text Json does it`() {
        val report = ImportReport(module = "a\"b\\c\n\u0001\u00A0\u007F\uD83D\uDE00é<>&'+")

        val escaped = """a\"b\\c\n\u0001\u00A0\u007F\uD83D\uDE00é<>&'+"""
        assertTrue(
            "\"module\": \"$escaped\"" in ReportJson.write(report),
            ReportJson.write(report),
        )
    }

    @Test
    fun `a file that is no report is refused with its line`() {
        val broken = assertFailsWith<ImportException> { ReportJson.read("{\n  \"module\": ,\n}", "x.json") }
        assertTrue("line 2" in broken.message.orEmpty(), broken.message)
        assertFailsWith<ImportException> { ReportJson.read("{ \"tables\": 5 }", "x.json") }
        assertFailsWith<ImportException> { ReportJson.read("{ \"formatVersion\": 2 }", "x.json") }
    }

    @Test
    fun `the command refuses a connection string as an argument without repeating it`() {
        val run = DbImportFolder(folder)
        val connection = "jdbc:postgresql://localhost/shop?password=Very-Secret-1"

        assertEquals(2, run.run("", "--module", "Shop", "--connection", connection))
        assertFalse("Very-Secret-1" in run.output, run.output)
        assertEquals(2, run.run("", "--module", "shop"))
        assertEquals(2, run.run("", "--module", "Shop", "--provider", "sqlserver"))
        assertEquals(2, run.run("", "--module", "Shop", "--ui"))
        assertEquals(1, run.run("", "--module", "Shop"))
        assertTrue("SHOP_DB" in run.output, run.output)
    }

    @Test
    fun `a connection string that is no JDBC URL is not repeated`() {
        val run = DbImportFolder(folder)

        assertEquals(1, run.run("Host=db;Password=Very-Secret-1", "--module", "Shop"))
        assertTrue("jdbc:postgresql://" in run.output, run.output)
        assertFalse("Very-Secret-1" in run.output, run.output)
    }
}
