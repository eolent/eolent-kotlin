package com.eolentislabs.eolent.cli.hosting

import java.io.IOException
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** What a Console or an identity provider answered: the status and the body's bytes. */
internal class HttpAnswer(
    val status: Int,
    val body: ByteArray,
) {
    val text: String get() = String(body, Charsets.UTF_8)
    val success: Boolean get() = status in 200..299
}

/** The one door to the network of the hosting commands, so that a test answers from memory. A failure to reach is an [IOException]. */
internal fun interface Http {
    fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): HttpAnswer
}

/** [Http] over the JDK's client: 60 seconds for an answer, and no redirect is followed (a token never goes to a host nobody named). */
internal class JdkHttp : Http {
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(TIMEOUT)
            .build()

    override fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): HttpAnswer {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body))
        headers.forEach { (name, value) -> request.header(name, value) }
        val response =
            try {
                client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted", interrupted)
            }
        return HttpAnswer(response.statusCode(), response.body())
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}

/**
 * What `eolent login` and `eolent deploy` touch outside themselves: the network, the folder of the sign-ins
 * (`~/.eolent`), the clock, the wait between two questions, where the person is told what to do, the environment
 * and a way to ask for a secret. Tests replace each of them.
 */
internal class HostingEnvironment(
    val http: Http = JdkHttp(),
    val homeFolder: Path = Path.of(System.getProperty("user.home"), ".eolent"),
    val now: () -> Instant = { Instant.now() },
    val delay: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
    val prompt: PrintStream = System.err,
    val variable: (String) -> String? = { System.getenv(it) },
    val readSecret: (String) -> String? = ::askForSecret,
    /** Asks a person at a terminal for one line; null when there is no terminal, and the answer is then an option. */
    val ask: (String) -> String? = ::askAtTerminal,
) {
    /** This environment with what is shown to a person going to [shown] instead: a tool call answers it. */
    fun showingTo(shown: PrintStream): HostingEnvironment =
        HostingEnvironment(http, homeFolder, now, delay, shown, variable, readSecret, ask)

    companion object {
        /** An environment that never asks anyone for anything (the MCP server's: it has no one to ask, and its input is the protocol). */
        fun withoutAsking(): HostingEnvironment = HostingEnvironment(readSecret = { null }, ask = { null })

        private fun askAtTerminal(question: String): String? {
            val console = System.console()?.takeIf { it.isTerminal } ?: return null
            System.err.print(question)
            System.err.flush()
            return console.readLine()
        }

        private fun askForSecret(name: String): String? {
            System.err.print("Value of the secret $name: ")
            System.err.flush()
            val console = System.console()
            return if (console != null) console.readPassword()?.concatToString() else readlnOrNull()
        }
    }
}
