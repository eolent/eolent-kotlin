package com.eolentislabs.eolent.cli

import com.eolentislabs.eolent.cli.mcp.McpCommand
import java.nio.file.Path
import kotlin.system.exitProcess

/** The `eolent` command line of the Kotlin stack. Started by the launcher (cli/launcher/Eolent.java) or with `java -jar`. */
fun main(args: Array<String>) {
    endWithLauncher()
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

/** Exit code of a command line whose launcher ended first. */
private const val LAUNCHER_GONE = 1

/**
 * When the launcher started this command line on another JDK (eolent.launcher.parent), it ends when the launcher ends: the
 * launcher's shutdown hook covers a normal stop, this covers a hard kill, which runs no hook.
 */
private fun endWithLauncher() {
    val parent = System.getProperty("eolent.launcher.parent")?.toLongOrNull() ?: return
    val launcher = ProcessHandle.of(parent)
    if (launcher.isEmpty) {
        exitProcess(LAUNCHER_GONE)
    }
    // halt, not exit: a launcher that is gone cannot be waited for, and no shutdown hook may keep this JVM alive. Output
    // still buffered by the command line may be lost, which only matters when the launcher died while it was writing.
    launcher.get().onExit().thenRun { Runtime.getRuntime().halt(LAUNCHER_GONE) }
}
