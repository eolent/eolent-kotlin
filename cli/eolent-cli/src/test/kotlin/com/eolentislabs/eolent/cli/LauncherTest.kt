package com.eolentislabs.eolent.cli

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs the launcher as a user does, `java Eolent.java ...` in a process of its own, with the command line's jar from a
 * repository the test lays out: a file: repository (as the release's staging repository), and over HTTP through a proxy.
 */
class LauncherTest {
    private val version = System.getProperty("eolent.cli.version")
    private val jar = Path.of(System.getProperty("eolent.cli.jar"))
    private val source = Path.of(System.getProperty("eolent.launcher.source"))
    private val work = Files.createTempDirectory("eolent-launcher-test")
    private val home = work.resolve("home")
    private val repository = work.resolve("repository")
    private val servers = mutableListOf<HttpServer>()

    init {
        val folder = repository.resolve("com/eolentislabs/eolent/eolent-cli/$version").createDirectories()
        Files.copy(jar, folder.resolve("eolent-cli-$version.jar"))
    }

    @AfterTest
    fun stop() {
        servers.forEach { it.stop(0) }
        work.toFile().deleteRecursively()
    }

    private val pin = sha256(jar)

    private fun launcher(sha: String = pin): Path {
        val text = TemplateEngine(mapOf("Version" to version, "Sha256" to sha)).render(source.readText())
        return work
            .resolve("pinned-${sha.take(8)}")
            .createDirectories()
            .resolve("Eolent.java")
            .also { it.writeText(text) }
    }

    private data class Run(
        val code: Int,
        val out: String,
        val err: String,
    )

    private fun run(
        launcher: Path,
        vararg args: String,
        properties: List<String> = listOf("-Deolent.repository=${repository.toUri()}"),
        environment: Map<String, String> = emptyMap(),
    ): Run {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command = listOf(java, "-Duser.home=$home") + properties + listOf(launcher.toString()) + args
        val process =
            ProcessBuilder(command)
                .redirectOutput(work.resolve("out.txt").toFile())
                .redirectError(work.resolve("err.txt").toFile())
                .also { builder ->
                    builder.environment().keys.removeAll(
                        listOf("EOLENT_REPOSITORY", "EOLENT_JAVA_HOME", "HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"),
                    )
                    builder.environment().putAll(environment)
                }.start()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "the launcher did not finish" }
        return Run(process.exitValue(), work.resolve("out.txt").readText(), work.resolve("err.txt").readText())
    }

    private fun cached() = home.resolve(".eolent/cli/$version/eolent-cli-$version.jar")

    @Test
    fun `downloads the pinned jar once, checks it and runs the command line in the same JVM`() {
        val launcher = launcher()
        val first = run(launcher, "version", "--json")
        assertEquals(0, first.code, first.err)
        assertTrue(first.out.trimStart().startsWith("{"), "stdout must hold only the report: ${first.out}")
        assertTrue(first.out.contains("SHA-256 $pin"), "the pin reaches the command line: ${first.out}")
        assertTrue(first.err.contains("Downloading eolent-cli $version"))
        assertTrue(cached().exists())

        val second = run(launcher, "version", "--json")
        assertEquals(0, second.code, second.err)
        assertFalse(second.err.contains("Downloading"), "the second start uses the cache: ${second.err}")
    }

    @Test
    fun `refuses a jar whose hash is not the pinned one and keeps nothing`() {
        val result = run(launcher("0".repeat(SHA_LENGTH)), "version")
        assertEquals(5, result.code)
        assertTrue(result.err.contains("not the pinned"))
        assertFalse(cached().exists())
        assertEquals(emptyList(), Files.list(cached().parent).use { files -> files.map { it.fileName.toString() }.toList() })
        assertEquals("", result.out)
    }

    @Test
    fun `a jar missing from a file repository is a failed download, exit 4, and leaves nothing`() {
        val empty = work.resolve("empty-repository").createDirectories()
        val result = run(launcher(), "version", properties = listOf("-Deolent.repository=${empty.toUri()}"))
        assertEquals(4, result.code, result.err)
        assertTrue(result.err.contains("Could not copy"))
        assertEquals(emptyList(), Files.list(cached().parent).use { files -> files.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `takes a plain folder as the repository, as EOLENT_REPOSITORY`() {
        val result = run(launcher(), "version", properties = emptyList(), environment = mapOf("EOLENT_REPOSITORY" to repository.toString()))
        assertEquals(0, result.code, result.err)
    }

    @Test
    fun `refuses a repository that is neither a URL nor a folder with exit 4`() {
        val result = run(launcher(), "version", properties = listOf("-Deolent.repository=ftp://eolent-repository.test/"))
        assertEquals(4, result.code, result.err)
        assertTrue(result.err.contains("neither a URL nor a folder"))
    }

    @Test
    fun `replaces a cached jar that no longer matches the pin`() {
        cached().parent.createDirectories()
        cached().writeText("tampered")
        val result = run(launcher(), "version", "--json")
        assertEquals(0, result.code, result.err)
        assertTrue(result.err.contains("does not match the pinned hash"))
        assertEquals(pin, sha256(cached()))
    }

    @Test
    fun `a copy without a pin starts nothing`() {
        val unpinned = work.resolve("unpinned").createDirectories().resolve("Eolent.java")
        Files.copy(source, unpinned)
        val result = run(unpinned, "version")
        assertEquals(6, result.code)
        assertTrue(result.err.contains("no pinned version"))
    }

    @Test
    fun `passes the exit code of the command line on`() {
        assertEquals(2, run(launcher(), "frobnicate").code)
    }

    @Test
    fun `java-home prints the JDK it runs on when that is a JDK 25 and writes nothing else`() {
        val result = run(launcher(), "java-home", properties = emptyList())
        assertEquals(0, result.code, result.err)
        assertEquals(Path.of(System.getProperty("java.home")).toRealPath().toString(), result.out.trim())
        assertFalse(cached().exists(), "java-home downloads nothing")
    }

    @Test
    fun `an EOLENT_JAVA_HOME that is not a JDK 25 stops it with exit 3 and its name`() {
        val old = fakeJdk("jdk-21", "21.0.9", script = null)
        val result = run(launcher(), "version", environment = mapOf("EOLENT_JAVA_HOME" to old.toString()))
        assertEquals(3, result.code, result.err)
        assertTrue(result.err.contains("EOLENT_JAVA_HOME is $old, which is JDK 21.0.9"), result.err)
        assertEquals("", result.out)
    }

    @Test
    fun `on another JDK the command line runs as a child process with the pin, its output and its exit code`() {
        if (windows) return // the stand-in JDK below is a shell script
        val other = fakeJdk("jdk-26", "26.0.1", script = Path.of(System.getProperty("java.home"), "bin", "java").toString())
        val environment = mapOf("EOLENT_JAVA_HOME" to other.toString())
        val result = run(launcher(), "version", "--json", environment = environment)
        assertEquals(0, result.code, result.err)
        assertTrue(result.out.trimStart().startsWith("{"), "stdout holds only the report: ${result.out}")
        assertTrue(result.out.contains("SHA-256 $pin"), "the pin reaches the child: ${result.out}")
        assertTrue(other.resolve("started").readText().contains("-Deolent.launcher.parent="), "the child knows its launcher")
        assertEquals(2, run(launcher(), "frobnicate", environment = environment).code)
    }

    /** A folder that looks like a JDK of the version: a release file and a bin/java (a script running the real one). */
    private fun fakeJdk(
        name: String,
        version: String,
        script: String?,
    ): Path {
        val home = work.resolve(name).createDirectories()
        home.resolve("release").writeText("JAVA_VERSION=\"$version\"\n")
        val java = home.resolve("bin").createDirectories().resolve(if (windows) "java.exe" else "java")
        java.writeText(
            if (script == null) {
                ""
            } else {
                """
                #!/bin/sh
                echo "$@" > '${home.resolve("started")}'
                exec '$script' "$@"
                """.trimIndent()
            },
        )
        java.toFile().setExecutable(true)
        return home
    }

    private val windows = System.getProperty("os.name").lowercase().contains("windows")

    @Test
    fun `downloads over HTTP through the proxy that http_proxyHost names`() {
        val proxied = CopyOnWriteArrayList<String>()
        val proxy = proxy(serve(), proxied)
        val result =
            run(
                launcher(),
                "version",
                properties =
                    listOf(
                        "-Deolent.repository=http://eolent-repository.test/",
                        "-Dhttp.proxyHost=127.0.0.1",
                        "-Dhttp.proxyPort=${proxy.address.port}",
                        "-Dhttp.nonProxyHosts=none.invalid",
                    ),
            )
        assertEquals(0, result.code, result.err)
        assertEquals(listOf("http://eolent-repository.test/com/eolentislabs/eolent/eolent-cli/$version/eolent-cli-$version.jar"), proxied)
    }

    @Test
    fun `falls back to the HTTP_PROXY environment variable`() {
        val proxied = CopyOnWriteArrayList<String>()
        val proxy = proxy(serve(), proxied)
        val result =
            run(
                launcher(),
                "version",
                properties = listOf("-Deolent.repository=http://eolent-repository.test/"),
                environment = mapOf("HTTP_PROXY" to "http://127.0.0.1:${proxy.address.port}"),
            )
        assertEquals(0, result.code, result.err)
        assertEquals(1, proxied.size)
    }

    @Test
    fun `NO_PROXY sends a listed host direct, past HTTP_PROXY`() {
        val repositoryServer = serve()
        val result =
            run(
                launcher(),
                "version",
                properties = listOf("-Deolent.repository=http://127.0.0.1:${repositoryServer.address.port}/"),
                // A proxy that nobody listens on: the download only works if it is bypassed.
                environment = mapOf("HTTP_PROXY" to "http://127.0.0.1:9", "NO_PROXY" to "localhost,127.0.0.1"),
            )
        assertEquals(0, result.code, result.err)
    }

    @Test
    fun `an https download goes to HTTPS_PROXY`() {
        val proxy = tunnelRecorder()
        val result =
            run(
                launcher(),
                "version",
                properties = listOf("-Deolent.repository=https://eolent-repository.test/"),
                environment = mapOf("HTTPS_PROXY" to "http://127.0.0.1:${proxy.localPort}"),
            )
        // The recorder answers nothing, so the download fails (exit 4) after the proxy was asked for the tunnel.
        assertEquals(4, result.code, result.err)
        assertEquals("CONNECT eolent-repository.test:443 HTTP/1.1", proxy.firstLine())
    }

    @Test
    fun `http_proxyHost alone leaves an https download to HTTPS_PROXY`() {
        val proxy = tunnelRecorder()
        val result =
            run(
                launcher(),
                "version",
                properties =
                    listOf(
                        "-Deolent.repository=https://eolent-repository.test/",
                        "-Dhttp.proxyHost=127.0.0.1",
                        "-Dhttp.proxyPort=9",
                    ),
                environment = mapOf("HTTPS_PROXY" to "http://127.0.0.1:${proxy.localPort}"),
            )
        assertEquals(4, result.code, result.err)
        assertEquals("CONNECT eolent-repository.test:443 HTTP/1.1", proxy.firstLine())
    }

    /** A proxy that records the first request line (an https download asks for a CONNECT tunnel) and closes each connection. */
    private class TunnelRecorder : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        private val line = java.util.concurrent.CompletableFuture<String>()
        val localPort: Int get() = socket.localPort

        init {
            // Every connection is read and closed: the HTTP client retries a tunnel that was refused.
            Thread.ofVirtual().start {
                val _ =
                    runCatching {
                        while (!socket.isClosed) {
                            socket.accept().use { line.complete(it.getInputStream().bufferedReader().readLine()) }
                        }
                    }
                line.complete(null)
            }
        }

        fun firstLine(): String? = line.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        override fun close() = socket.close()
    }

    private val recorders = mutableListOf<TunnelRecorder>()

    private fun tunnelRecorder() = TunnelRecorder().also { recorders += it }

    @AfterTest
    fun closeRecorders() = recorders.forEach { it.close() }

    /** The repository over HTTP. */
    private fun serve(): HttpServer =
        server { exchange ->
            val file = repository.resolve(exchange.requestURI.path.removePrefix("/"))
            if (Files.isRegularFile(file)) {
                exchange.sendResponseHeaders(OK, Files.size(file))
                exchange.responseBody.use { Files.copy(file, it) }
            } else {
                exchange.sendResponseHeaders(NOT_FOUND, -1)
            }
        }

    /** A forward proxy: records the absolute URI it is asked for and fetches the path from the repository server. */
    private fun proxy(
        target: HttpServer,
        seen: MutableList<String>,
    ): HttpServer =
        server { exchange ->
            seen += exchange.requestURI.toString()
            val upstream = URI("http://127.0.0.1:${target.address.port}${exchange.requestURI.path}").toURL().openStream()
            val bytes = upstream.use { it.readAllBytes() }
            exchange.sendResponseHeaders(OK, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

    private fun server(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange -> exchange.use(handler) }
            start()
            servers += this
        }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        const val SHA_LENGTH = 64
        const val OK = 200
        const val NOT_FOUND = 404

        fun sha256(file: Path): String =
            java.util.HexFormat
                .of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    }
}
