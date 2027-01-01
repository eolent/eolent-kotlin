package com.eolentislabs.eolent.cli

import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent load plan|duplicates|run|check|close`: builds the load project of the application (`loader/`), which holds its
 * modules, and runs it with the words as they are. Its exit code is the answer: 0 done, 1 refused or failed, 2 a wrong
 * command line.
 */
internal class LoadForward(
    private val out: PrintStream,
    private val runner: ToolRunner,
    private val environment: Map<String, String>,
) {
    private val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")

    fun run(
        words: List<String>,
        workingDirectory: Path,
    ): Int {
        val project = workingDirectory.resolve(LoadProject.FOLDER)
        if (Application.at(workingDirectory) == null || !Files.isRegularFile(project.resolve("build.gradle.kts"))) {
            out.println("Error: there is no load project here (${LoadProject.FOLDER}/): run `eolent load add` first.")
            return FAILED
        }
        // As in migrations apply: a generated application asks EOLENT_REPOSITORY for the Eolent artifacts first.
        val repository =
            environment["EOLENT_REPOSITORY"]?.takeIf { it.isNotBlank() }?.let { listOf("-Peolent.repository=$it") }.orEmpty()
        val gradlew = workingDirectory.resolve(if (windows) "gradlew.bat" else "./gradlew").toString()
        // Built first and run from what the build made, so the answer holds nothing of the build.
        val built = runner.run(listOf(gradlew, ":${LoadProject.FOLDER}:installDist", "-q") + repository, workingDirectory)
        if (built.exitCode != 0) {
            out.println(WebTool.tail(built.stdout + "\n" + built.stderr))
            out.println("Error: the load project does not build.")
            return FAILED
        }
        val start = "build/install/${LoadProject.FOLDER}/bin/${LoadProject.FOLDER}${if (windows) ".bat" else ""}"
        val result = runner.unlimited(listOf(project.resolve(start).toString()) + words.drop(1), workingDirectory)
        out.print(result.stdout)
        val known = result.exitCode in DONE..WRONG_COMMAND_LINE
        // A program that did not come to its command says why on the error stream only.
        if (!known || (result.exitCode != DONE && result.stdout.isBlank())) out.println(WebTool.tail(result.stderr))
        return if (known) result.exitCode else FAILED
    }

    companion object {
        private const val DONE = 0
        private const val FAILED = 1
        private const val WRONG_COMMAND_LINE = 2
        private val COMMANDS = setOf("plan", "duplicates", "run", "check", "close")

        fun takes(words: List<String>): Boolean = words.size > 1 && words[0] == "load" && words[1] in COMMANDS && "--help" !in words
    }
}
