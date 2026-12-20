package com.eolentislabs.eolent.cli.mcp

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ToolRunner
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider
import io.modelcontextprotocol.spec.McpSchema
import tools.jackson.databind.json.JsonMapper
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * `eolent mcp [--root <folder>] [--allow-database]`: the development-time MCP server over stdin and stdout. Stdout
 * belongs to the protocol, so System.out is pointed at stderr before anything else runs; the server stops when the
 * client closes stdin.
 */
internal class McpCommand(
    private val root: Path,
    private val allowDatabase: Boolean,
    private val runner: ToolRunner,
    private val hosting: HostingEnvironment = HostingEnvironment.withoutAsking(),
) {
    // Every call holds the read lock; the end of input takes the write lock, so a write tool in progress (files half
    // written, npm running) finishes before the process exits.
    private val calls = ReentrantReadWriteLock()

    // Write tools run one at a time: two in one folder could take the same migration version or interleave their edits
    // of the shared build files and manifests. Read tools stay concurrent.
    private val writes = ReentrantLock()

    /** The tools a client gets: the read and write tools, and apply_migrations only with --allow-database. */
    fun tools(): List<McpSchema.Tool> = ToolSpecs.read + ToolSpecs.write + listOfNotNull(ToolSpecs.applyMigrations.takeIf { allowDatabase })

    /** Answers one call: the tool [name] with [arguments] (null when the client sent none). */
    fun call(
        name: String,
        arguments: Map<String, Any?>?,
    ): McpSchema.CallToolResult {
        val files = AppFiles(root)
        val given = arguments.orEmpty()
        return when {
            ToolSpecs.read.any { it.name() == name } -> ReadTools(files) { DocIndex(files.appRoot) }.call(name, given)
            tools().any { it.name() == name } -> WriteTools(files, runner, allowDatabase, hosting).call(name, given)
            else -> Results.failed("no tool \"$name\"")
        }
    }

    /** Serves [input] and [output] until the client closes [input]; 0 then. */
    fun serve(
        input: InputStream,
        output: OutputStream,
    ): Int {
        val closed = CountDownLatch(1)
        val watched =
            object : FilterInputStream(input) {
                override fun read(): Int = super.read().also { if (it < 0) closed.countDown() }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int = super.read(b, off, len).also { if (it < 0) closed.countDown() }
            }
        val transport = StdioServerTransportProvider(JacksonMcpJsonMapper(JsonMapper.builder().build()), watched, output)
        var server =
            McpServer
                .sync(transport)
                .serverInfo("eolent", CliApp.cliVersion)
                .instructions(ToolSpecs.INSTRUCTIONS)
                .capabilities(
                    McpSchema.ServerCapabilities
                        .builder()
                        .tools(false)
                        .build(),
                )
        for (tool in tools()) {
            server =
                server.toolCall(tool) { _, request ->
                    calls.read {
                        if (tool in
                            ToolSpecs.read
                        ) {
                            call(request.name(), request.arguments())
                        } else {
                            writes.withLock { call(request.name(), request.arguments()) }
                        }
                    }
                }
        }
        val running = server.build()
        closed.await()
        calls.write { running.closeGracefully() }
        return 0
    }

    companion object {
        /** Runs the server on this process's stdin and stdout, with System.out moved to stderr first. */
        fun main(
            root: Path,
            allowDatabase: Boolean,
            runner: ToolRunner,
        ): Int {
            val protocol = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true)
            System.setOut(System.err)
            return McpCommand(root, allowDatabase, runner).serve(System.`in`, protocol)
        }
    }
}
