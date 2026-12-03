package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliAppTest {
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()

    private fun run(vararg words: String): Int =
        CliApp(PrintStream(out, true), PrintStream(err, true)).run(words.toList(), Path.of("/work"))

    @Test
    fun `help prints the usage`() {
        assertEquals(0, run("help"))
        assertTrue(out.toString().contains("eolent <command>"))
    }

    @Test
    fun `version reports the build's version as JSON and nothing else on stdout`() {
        assertEquals(0, run("version", "--json"))
        val report = JsonMapper.builder().build().readTree(out.toString())
        assertEquals("version", report["command"].asString())
        assertEquals(true, report["ok"].asBoolean())
        assertEquals("eolent-cli ${System.getProperty("eolent.cli.version")}", report["steps"][0]["target"].asString())
    }

    @Test
    fun `an unknown command is a usage error with exit code 2`() {
        assertEquals(2, run("frobnicate"))
        assertTrue(err.toString().contains("unknown command 'frobnicate'"))
        assertEquals("", out.toString())
    }

    @Test
    fun `an unknown option is a usage error`() {
        assertEquals(2, run("version", "--verbose", "--json"))
        val report = JsonMapper.builder().build().readTree(out.toString())
        assertEquals(false, report["ok"].asBoolean())
    }

    @Test
    fun `--help after a command shows the usage and runs nothing`() {
        assertEquals(0, run("new", "Tickets", "--help"))
        assertTrue(out.toString().contains("eolent <command>"))
    }

    @Test
    fun `no command is a usage error`() {
        assertEquals(2, run())
    }
}
