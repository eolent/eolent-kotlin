package com.eolentislabs.eolent.web.openapi

import org.springframework.boot.SpringApplication
import org.springframework.boot.context.event.ApplicationStartedEvent
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationListener
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.system.exitProcess

/**
 * `--eolent.openapi.export=<file>`: the host starts on a free port without a database (eolent-kernel-data's export
 * settings), writes its own `/openapi/v1.json` to the file and exits, before any application runner (seeds, bootstraps)
 * runs. A web project generates its typed client from that file. The description is the one the host serves, without
 * `servers` (it would name this short-lived host). Exit code 0 when written, 1 otherwise.
 */
public class EolentOpenApiExport : ApplicationListener<ApplicationStartedEvent> {
    override fun onApplicationEvent(event: ApplicationStartedEvent) {
        val target = event.applicationContext.environment.getProperty(EXPORT)
        if (target.isNullOrBlank()) return
        val context = event.applicationContext
        val port = (context as? WebServerApplicationContext)?.webServer?.port
        val path = context.environment.getProperty("springdoc.api-docs.path", "/openapi/v1.json")
        val code =
            if (port == null) {
                System.err.println("eolent: the API description could not be written: the export needs the host's web server")
                1
            } else {
                export(URI.create("http://127.0.0.1:$port$path"), Path.of(target))
            }
        exitProcess(SpringApplication.exit(context, { code }))
    }

    internal companion object {
        const val EXPORT = "eolent.openapi.export"
        const val OK = 200
        val TIMEOUT: Duration = Duration.ofSeconds(60)
        val mapper: JsonMapper = JsonMapper.builder().build()

        /**
         * Fetches the description at [source] and writes it to [target] without `servers`; 0 when written, 1 otherwise
         * (a host that does not answer within [TIMEOUT] included). Separate from the listener so it can be tested
         * without ending the process.
         */
        fun export(
            source: URI,
            target: Path,
            timeout: Duration = TIMEOUT,
        ): Int =
            runCatching {
                val client = HttpClient.newBuilder().connectTimeout(timeout).build()
                val request =
                    HttpRequest
                        .newBuilder(source)
                        .timeout(timeout)
                        .GET()
                        .build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                check(response.statusCode() == OK) { "the host answered ${source.path} with HTTP ${response.statusCode()}" }
                // The server the description names is this short-lived host on a random port: meaningless in a file.
                val description = mapper.readTree(response.body()) as ObjectNode
                description.remove("servers")
                val file = target.toAbsolutePath()
                Files.createDirectories(file.parent)
                Files.writeString(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(description))
                System.err.println("eolent: the API description is in $file")
                0
            }.getOrElse { failure ->
                System.err.println("eolent: the API description could not be written: $failure")
                1
            }
    }
}
