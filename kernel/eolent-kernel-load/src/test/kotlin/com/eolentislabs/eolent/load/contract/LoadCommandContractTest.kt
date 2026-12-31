package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadCommandLine
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadPlanRequest
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.LoadTerminal
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files

/** The commands of a load program. */
@Suppress("FunctionNaming", "MaxLineLength")
class LoadCommandContractTest : LoadHarness() {
    private class Answer(
        val exit: Int,
        val output: String,
    )

    private fun command(
        host: Host,
        vararg args: String,
        typed: String? = null,
    ): Answer {
        val output = StringBuilder()
        val variables = mapOf("EOLENT_LOAD_KEY" to KEY_TEXT)
        val terminal = LoadTerminal(output, { typed }, typed != null, variables::get)
        val all =
            args.toList() +
                listOf(
                    "--mapping",
                    folder.resolve("mapping.json").toString(),
                    "--folder",
                    folder.toString(),
                    "--tenant",
                    TENANT_A.toString(),
                )
        val exit = LoadCommandLine.run(host.context, all.toTypedArray(), terminal)
        return Answer(exit, output.toString())
    }

    private fun mapping(text: String) {
        Files.writeString(folder.resolve("mapping.json"), text)
    }

    private fun bill(
        id: Int,
        net: Int,
        number: String = "X-$id",
        client: Int = 1,
    ): Map<String, Any?> = mapOf("id" to id, "client_id" to client, "no" to number, "net" to net, "issued" to "2024-03-05")

    @Test
    fun `an error that stops a command says what to do, and where only when asked`() {
        val host = host()
        mapping(MAPPING)
        writeSample()
        host.switches.before = { _ -> error("the process stops with Jana in its message") }

        val quiet = command(host, "run")
        val verbose = command(host, "run", "--verbose")

        assertThat(quiet.exit).isEqualTo(1)
        assertThat(quiet.output)
            .startsWith("Error: The run stopped: IllegalStateException.\nWhat a run committed stays")
            .doesNotContain("\tat ", "Jana")
        assertThat(verbose.output).contains("\tat ").doesNotContain("Jana")
    }

    @Test
    fun `the commands take a load from a plan to a close`() {
        val host = host()
        mapping(CHECKED)
        write("clients", clients(2))
        val bill = bills(1)[0].also { it["client_id"] = 1 }
        write("bills", listOf(bill, bill(3, 30, client = 9)))

        val plan = command(host, "plan")

        assertThat(plan.exit).isZero()
        assertThat(plan.output)
            .contains("Sales.Invoice from bills: 2 rows, 1 would be rejected")
            .contains("Sales.Invoice customerId Eolent.Validation.UnknownValue: 1 (oldshop:bills:3)")
        assertThat(host.count("eolent_load_map")).isZero()
        assertThat(folder.resolve("users.csv")).doesNotExist()
        val json = JsonMapper().readTree(command(host, "run", "--dry-run", "--json").output)
        assertThat(json.get("dryRun").booleanValue()).isTrue()
        assertThat(json.get("result").get("rejected").size()).isEqualTo(1)
        assertThat(host.count("eolent_load_map")).isZero()

        assertThat(command(host, "run").exit).isZero()
        val failed = command(host, "check")
        assertThat(failed.exit).isEqualTo(1)
        assertThat(failed.output).contains("NOT PASSED")
        assertThat(folder.resolve("report").resolve("report.html")).exists()
        assertThat(command(host, "close", "--confirm").output).contains("did not pass")

        write("bills", listOf(bill))
        command(host, "run")
        assertThat(command(host, "check", "--dry-run").exit).isZero()
        // A dry check counts for nothing.
        assertThat(command(host, "close", "--confirm").output).contains("no check")
        assertThat(command(host, "check").exit).isZero()
        // A dry check that fails takes the pass away; a recorded one that passes records it again.
        write("bills", listOf(bill, bill(2, 30)))
        val dry = command(host, "check", "--dry-run")
        assertThat(dry.output).contains("a pass of an earlier check no longer counts")
        assertThat(command(host, "close", "--confirm").output).contains("did not pass")
        write("bills", listOf(bill))
        assertThat(command(host, "check").exit).isZero()
        assertThat(command(host, "close", "--dry-run").exit).isZero()
        assertThat(command(host, "close").output).contains("no terminal")
        // With --json the output is the answer alone; the question goes elsewhere.
        assertThat(
            JsonMapper
                .builder()
                .build()
                .readTree(command(host, "close", "--json").output)["ok"]
                .asBoolean(),
        ).isFalse()
        assertThat(command(host, "close", typed = "no").exit).isEqualTo(1)
        assertThat(command(host, "close", typed = "yes").exit).isZero()
        assertThat(command(host, "run").exit).isEqualTo(1)
        assertThat(command(host, "run", "--reopen").exit).isZero()
        assertThat(command(host, "check", "--confirm").exit).isEqualTo(2)
    }

    @Test
    fun `a check of a mapping without checks says so`() {
        val host = host()
        mapping(PROJECTS)
        write("projects", listOf(mapOf("id" to 1, "title" to "one")))
        command(host, "run")

        val check = command(host, "check")

        assertThat(check.exit).isZero()
        assertThat(check.output).contains("declares no checks of its own")
    }

    @Test
    fun `a plan says that the store cannot raise a series before a run is refused for it`() {
        val host = host(extra = listOf(LoadValuesContractTest.StoreThatCannotRaise::class.java))
        mapping(WITH_SERIES)
        write("clients", clients(1))
        write("bills", listOf(bill(1, 1, "INV-7")))

        val plan = command(host, "plan")

        assertThat(plan.output).contains("cannot raise a series")
        assertThat(plan.exit).isNotZero()
    }

    // A field of "later" that names a row further down is filled by the run, so the plan does not count it; only the row
    // without any target stays.
    @Test
    fun `a plan counts only the later references that no row fills`() {
        val host = host()

        fun person(
            id: Int,
            referrer: Int,
        ): Map<String, Any?> = mapOf("id" to id, "code" to "P$id", "last" to "old-$id", "referrer" to referrer)
        write("clients", listOf(person(1, 2), person(2, 1), person(3, 99)))
        write("deals", emptyList())

        val plan =
            host.context
                .getBean(LoadRunnerFactory::class.java)
                .runner()
                .plan(LoadPlanRequest(LoadMapping.parse(PEOPLE), FolderLoadSource(folder), TENANT_A))
        val run = run(host, mapping = PEOPLE)

        assertThat(plan.marked.filter { it.code == "unresolved" }.map { it.field to it.count }).containsExactly("referredById" to 1)
        assertThat(run.marked.filter { it.code == "unresolved" }).hasSize(1)
    }
}
