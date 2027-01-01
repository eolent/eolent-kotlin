package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.zip.ZipFile

/**
 * The paths that the modules of an application already serve, read from their manifests and from nothing that runs the
 * application: the `module.json` files under `modules/`, and those inside the libraries of the host's runtime classpath
 * (an installed add-on carries its manifest in its jar), which Gradle lists after resolving them.
 */
internal class ServedPaths(
    private val root: Path,
    private val runner: ToolRunner?,
    private val environment: Map<String, String>,
) {
    /**
     * @property problem why the new list and records cannot be served, or null.
     * @property unchecked why the installed libraries were not read, for the person who runs the command, or null.
     */
    data class Result(
        val problem: String?,
        val unchecked: String?,
    )

    private data class Source(
        val text: String,
        val name: String,
    )

    /** Whether another module serves `/api/v1/{segment}` or `/api/v1/{segment}/{id}`; a [dryRun] runs no Gradle, and says so. */
    fun check(
        segment: String,
        dryRun: Boolean,
    ): Result =
        check(listOf(segment), dryRun) {
            "Give the entity another name or plural, so that its path differs (--plural ${suggestion(it)}, " +
                "or a longer name of the entity)"
        }

    /**
     * The same for several new paths at once, listing the libraries once; [remedy] says how to change a taken one. The
     * manifest of the module [own] (its directory under modules/) is not another module's and is not read.
     */
    fun check(
        segments: List<String>,
        dryRun: Boolean,
        own: String? = null,
        remedy: (String) -> String,
    ): Result {
        if (segments.isEmpty()) return Result(null, null)
        val (libraries, unchecked) =
            when {
                environment[CHECK] == SOURCES_ONLY -> emptyList<Source>() to null
                dryRun -> onlyOwnModules("a dry run does not list the libraries")
                else -> libraryManifests()
            }
        val manifests = sourceManifests().filterNot { own != null && it.name.startsWith("modules/$own/") } + libraries
        val problem =
            segments.firstNotNullOfOrNull { segment -> manifests.firstNotNullOfOrNull { taken(it, segment, remedy) } }
        return Result(problem, unchecked)
    }

    // Why [source] takes the path, or null.
    private fun taken(
        source: Source,
        segment: String,
        remedy: (String) -> String,
    ): String? {
        val manifest = runCatching { mapper.readTree(source.text) }.getOrNull() ?: return null
        val path = manifest.paths().firstOrNull { serves(it, segment) } ?: return null
        val module = manifest["name"]?.asString() ?: "?"
        return "$path is already served by the module $module (${source.name}), and two modules cannot serve one path. " +
            "${remedy(segment)}; nothing was written"
    }

    private fun JsonNode.paths(): List<String> = this["operations"]?.mapNotNull { it["path"]?.asString() }.orEmpty()

    private fun serves(
        path: String,
        segment: String,
    ): Boolean {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.size !in LIST_PARTS..RECORD_PARTS || parts[0] != "api" || parts[1] != "v1") return false
        return parts[2].equals(segment, ignoreCase = true) && (parts.size == LIST_PARTS || parts[LIST_PARTS].startsWith("{"))
    }

    // A word to start from: units -> MyUnits.
    private fun suggestion(segment: String): String =
        "My" + segment.split('-').joinToString("") { word -> word.replaceFirstChar { it.uppercase(Locale.ROOT) } }

    private fun sourceManifests(): List<Source> {
        val modules = root.resolve("modules")
        if (!Files.isDirectory(modules)) return emptyList()
        val files =
            Files.walk(modules, DEPTH).use { found ->
                found
                    .filter { SOURCE.matches(root.relativize(it).toString().replace('\\', '/')) }
                    .sorted()
                    .toList()
            }
        return files.map { Source(Files.readString(it), root.relativize(it).toString().replace('\\', '/')) }
    }

    private fun onlyOwnModules(why: String): Pair<List<Source>, String> =
        emptyList<Source>() to "only the paths of your own modules were checked, not those of the installed ones: $why"

    private fun failedToList(reason: String) =
        onlyOwnModules("./gradlew did not list the libraries ($reason). Build the application and see that it starts")

    // The manifests inside the libraries; a failure to list them does not stop the command, it is said instead.
    private fun libraryManifests(): Pair<List<Source>, String?> {
        val wrapper = root.resolve(if (windows) "gradlew.bat" else "gradlew")
        val tool = runner ?: return emptyList<Source>() to null
        if (!Files.isRegularFile(wrapper)) return onlyOwnModules("there is no ${wrapper.fileName} to list the libraries")
        val script = Files.createTempFile("eolent-classpath", ".gradle")
        try {
            Files.writeString(script, INIT_SCRIPT)
            val repository =
                environment["EOLENT_REPOSITORY"]
                    ?.takeIf { it.isNotBlank() }
                    ?.let { listOf("-Peolent.repository=$it") }
                    .orEmpty()
            val command =
                listOf(wrapper.toString(), "-q", "--no-configuration-cache", "--init-script", script.toString(), TASK) + repository
            // A wrapper that cannot be started (not executable, say) is a failure to list them like any other.
            val result =
                runCatching { tool.run(command, root) }.getOrElse { return failedToList(it.message ?: it.javaClass.simpleName) }
            if (result.exitCode != 0) {
                return failedToList(
                    (result.stderr + "\n" + result.stdout).lines().firstOrNull { it.trimStart().startsWith(">") }?.trim()
                        ?: "exit code ${result.exitCode}",
                )
            }
            val jars =
                result.stdout
                    .lines()
                    .filter { it.startsWith(LINE) }
                    .map { Path.of(it.removePrefix(LINE)) }
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
            return jars.flatMap(::manifestsOf) to null
        } finally {
            Files.deleteIfExists(script)
        }
    }

    // A jar that cannot be read is found by the build, not here.
    private fun manifestsOf(jar: Path): List<Source> =
        runCatching {
            ZipFile(jar.toFile()).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .filter { EMBEDDED.matches(it.name) }
                    .map { entry -> Source(zip.getInputStream(entry).use { String(it.readBytes()) }, "library ${jar.fileName}") }
                    .toList()
            }
        }.getOrDefault(emptyList())

    private val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")

    companion object {
        /** `sources` reads only the application's own manifests and runs nothing: offline, or in a test. */
        const val CHECK = "EOLENT_PATH_CHECK"
        const val SOURCES_ONLY = "sources"

        private const val TASK = "eolentRuntimeClasspath"
        private const val LINE = "eolent-library: "
        private const val DEPTH = 10
        private const val LIST_PARTS = 3
        private const val RECORD_PARTS = 4
        private val SOURCE = Regex("""modules/[^/]+/[^/]+/src/main/resources/META-INF/eolent/modules/[^/]+/module\.json""")
        private val EMBEDDED = Regex("""META-INF/eolent/modules/[^/]+/module\.json""")
        private val mapper = JsonMapper.builder().build()

        // Projects of the build are left out: their manifests are read from the sources, and nothing is compiled.
        private val INIT_SCRIPT =
            """
            gradle.rootProject { host ->
                host.afterEvaluate {
                    host.tasks.register('$TASK') {
                        doLast {
                            host.configurations.runtimeClasspath.incoming.artifactView {
                                componentFilter { !(it instanceof org.gradle.api.artifacts.component.ProjectComponentIdentifier) }
                            }.files.each { println '$LINE' + it.absolutePath }
                        }
                    }
                }
            }
            """.trimIndent()
    }
}
