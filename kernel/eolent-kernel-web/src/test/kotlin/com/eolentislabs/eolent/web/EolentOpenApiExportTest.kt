package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.web.openapi.EolentOpenApiExport
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The export's contract without ending the process: 0 and the description without `servers`, or 1 and no file. */
class EolentOpenApiExportTest {
    private val folder = Files.createTempDirectory("eolent-export-test")
    private val target = folder.resolve("openapi/v1.json")
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { it.start() }

    @AfterTest
    fun stop() {
        server.stop(0)
        folder.toFile().deleteRecursively()
    }

    private fun answer(
        status: Int,
        body: String,
        delayMillis: Long = 0,
    ) = server.createContext("/openapi/v1.json") { exchange ->
        Thread.sleep(delayMillis)
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private val source get() = URI.create("http://127.0.0.1:${server.address.port}/openapi/v1.json")

    @Test
    fun `writes the served description without servers`() {
        answer(200, """{"openapi":"3.1.0","servers":[{"url":"http://127.0.0.1:1"}],"paths":{"/api/v1/x":{}}}""")
        assertEquals(0, EolentOpenApiExport.export(source, target))
        val written = JsonMapper.builder().build().readTree(target.readText())
        assertFalse(written.has("servers"))
        assertTrue(written["paths"].has("/api/v1/x"))
    }

    @Test
    fun `a failed answer is exit code 1 and writes nothing`() {
        answer(500, "boom")
        assertEquals(1, EolentOpenApiExport.export(source, target))
        assertFalse(target.exists())
    }

    @Test
    fun `a host that does not answer in time is exit code 1`() {
        answer(200, "{}", delayMillis = 2_000)
        assertEquals(1, EolentOpenApiExport.export(source, target, timeout = Duration.ofMillis(300)))
        assertFalse(target.exists())
    }
}
