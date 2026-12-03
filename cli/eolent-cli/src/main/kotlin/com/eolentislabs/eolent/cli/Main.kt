package com.eolentislabs.eolent.cli

import java.nio.file.Path
import kotlin.system.exitProcess

/** The `eolent` command line of the Kotlin stack. Started by the launcher (cli/launcher/Eolent.java) or with `java -jar`. */
fun main(args: Array<String>) {
    val code = CliApp(System.out, System.err).run(args.toList(), Path.of("").toAbsolutePath())
    System.out.flush()
    exitProcess(code)
}
