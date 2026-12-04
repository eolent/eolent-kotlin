package com.eolentislabs.eolent.cli

import com.eolentislabs.eolent.cli.mcp.McpCommand
import java.nio.file.Path
import kotlin.system.exitProcess

/** The `eolent` command line of the Kotlin stack. Started by the launcher (cli/launcher/Eolent.java) or with `java -jar`. */
fun main(args: Array<String>) {
    val words = args.toList()
    val parsed = Args.parse(words)
    // eolent mcp serves the protocol on stdout until the client leaves: it writes no report.
    if (parsed.positional == listOf("mcp") && parsed.problem == null && !parsed.help) {
        val root = parsed.option("root")?.let { Path.of(it) } ?: Path.of("")
        exitProcess(McpCommand.main(root.toAbsolutePath(), parsed.flag("allow-database"), ProcessRunner))
    }
    val code = CliApp(System.out, System.err).run(words, Path.of("").toAbsolutePath())
    System.out.flush()
    exitProcess(code)
}
