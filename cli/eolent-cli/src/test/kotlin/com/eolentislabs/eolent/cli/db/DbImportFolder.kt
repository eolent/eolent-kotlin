package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ProcessRunner
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A folder in which the command runs as a person would run it. */
internal class DbImportFolder(
    val root: Path,
) {
    var output = ""
        private set

    fun path(file: String): Path = root.resolve("import").resolve(file)

    fun read(file: String = "Shop.import.json"): String = path(file).readText()

    fun report(module: String = "Shop"): ImportReport = ReportJson.read(read("$module.import.json"), module)

    fun put(
        file: String,
        text: String,
    ) {
        path(file).parent.createDirectories()
        path(file).writeText(text)
    }

    fun change(
        module: String = "Shop",
        change: (ImportReport) -> Unit,
    ) {
        val report = report(module)
        change(report)
        put("$module.import.json", ReportJson.write(report))
    }

    /** What a person at a terminal types when asked; null, as where there is no terminal. */
    var typed: String? = null

    /** Runs `eolent db import` with [connection] in the environment variable SHOP_DB. */
    fun run(
        connection: String,
        vararg words: String,
    ): Int = command(connection, listOf("db", "import", "--connection", "SHOP_DB") + words)

    /** Runs any command with [connection] in the environment variable SHOP_DB. */
    fun command(
        connection: String,
        line: List<String>,
    ): Int {
        val bytes = ByteArrayOutputStream()
        val stream = PrintStream(bytes, true, Charsets.UTF_8)
        val hosting =
            HostingEnvironment(
                homeFolder = root.resolve("home"),
                prompt = stream,
                variable = { name -> connection.takeIf { name == "SHOP_DB" } },
                readSecret = { null },
                ask = { typed },
            )
        val exit = CliApp(stream, stream, ProcessRunner, hosting).run(line, root)
        output = bytes.toString(Charsets.UTF_8)
        return exit
    }

    /** Everything the command wrote, to search for what must not be there. */
    fun everything(): String =
        output + Files.walk(root).use { files -> files.filter { it.isRegularFile() }.toList().joinToString("") { it.readText() } }
}

internal fun ImportReport.column(
    table: String,
    column: String,
): ReportColumn = table(table)!!.columns.single { it.column == column }
