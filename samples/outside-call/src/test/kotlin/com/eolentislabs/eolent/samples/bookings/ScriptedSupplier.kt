package com.eolentislabs.eolent.samples.bookings

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** What the supplier does with the next bookings. */
enum class Behaviour { BOOK, REFUSE, TURN_AWAY, LOSE_THE_ANSWER, FAIL_AFTER_THE_WORK, NEVER_ARRIVES }

/** A supplier on a local port: it books one reference once, answers a question about a reference, and can misbehave. */
class ScriptedSupplier : AutoCloseable {
    @Volatile var mode = Behaviour.BOOK

    @Volatile var down = false

    /** Runs once, after the next booking is made and before it is answered. */
    @Volatile var onBooked: (() -> Unit)? = null

    val bookings = ConcurrentHashMap<String, String>()
    val posts = AtomicInteger()
    val gets = AtomicInteger()

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    val baseUrl: String

    init {
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/bookings") { exchange ->
            // Closing an exchange without an answer closes the connection: the caller gets none.
            exchange.use { if (it.requestMethod == "GET") question(it) else booking(it) }
        }
        server.start()
        baseUrl = "http://${server.address.address.hostAddress}:${server.address.port}"
    }

    fun reset() {
        mode = Behaviour.BOOK
        down = false
        onBooked = null
        bookings.clear()
        posts.set(0)
        gets.set(0)
    }

    private fun question(exchange: HttpExchange) {
        // It answers and tells nothing, say with a credential that has run out: not the same as "no such booking".
        if (down) return answer(exchange, 403, null)
        gets.incrementAndGet()
        val number = bookings[exchange.requestURI.path.substringAfterLast('/')]
        answer(exchange, if (number == null) 404 else 200, number)
    }

    private fun booking(exchange: HttpExchange) {
        posts.incrementAndGet()
        val reference = Regex("\"reference\":\"([^\"]+)\"").find(exchange.requestBody.reader().readText())!!.groupValues[1]
        when (mode) {
            Behaviour.REFUSE -> {
                return answer(exchange, 409, null)
            }

            Behaviour.TURN_AWAY -> {
                return answer(exchange, 401, null)
            }

            Behaviour.NEVER_ARRIVES -> {
                return
            }

            else -> {}
        }
        val number = bookings.computeIfAbsent(reference) { "S-${bookings.size + 1}" }
        onBooked?.also { onBooked = null }?.invoke()
        when (mode) {
            Behaviour.LOSE_THE_ANSWER -> {}

            Behaviour.FAIL_AFTER_THE_WORK -> {
                answer(exchange, 502, null)
            }

            else -> {
                answer(exchange, 201, number)
            }
        }
    }

    private fun answer(
        exchange: HttpExchange,
        status: Int,
        number: String?,
    ) {
        val body = number?.let { "{\"number\":\"$it\"}".toByteArray() }
        if (body != null) exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, body?.size?.toLong() ?: -1)
        body?.let(exchange.responseBody::write)
    }

    override fun close() = server.stop(0)
}
