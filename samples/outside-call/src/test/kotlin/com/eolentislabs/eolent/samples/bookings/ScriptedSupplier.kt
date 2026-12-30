package com.eolentislabs.eolent.samples.bookings

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** What the supplier does with the next bookings. */
enum class Behaviour { BOOK, REFUSE, TURN_AWAY, LOSE_THE_ANSWER, FAIL_AFTER_THE_WORK, ANSWER_UNREADABLY, NEVER_ARRIVES }

/** An answer given to a question instead of the supplier's own. */
class Scripted(
    val status: Int,
    val type: String = "application/json",
    val body: String = "",
)

/** A supplier on a local port: it books one reference once, answers a question about a reference, and can misbehave. */
class ScriptedSupplier : AutoCloseable {
    @Volatile var mode = Behaviour.BOOK

    @Volatile var down = false

    /** Runs once, after the next booking is made and before it is answered. */
    @Volatile var onBooked: (() -> Unit)? = null

    /** Answers a question about a reference instead of the supplier, when it returns something. */
    @Volatile var lookup: ((String) -> Scripted?)? = null

    /** The references asked about, in order. */
    val asked = ConcurrentLinkedQueue<String>()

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
        lookup = null
        asked.clear()
        bookings.clear()
        posts.set(0)
        gets.set(0)
    }

    private fun question(exchange: HttpExchange) {
        // It answers and tells nothing, say with a credential that has run out: not the same as "no such booking".
        if (down) return answer(exchange, 403, null)
        gets.incrementAndGet()
        val reference = exchange.requestURI.path.substringAfterLast('/')
        asked += reference
        val scripted = lookup?.invoke(reference)
        if (scripted != null) return send(exchange, scripted)
        val number = bookings[reference]
        if (number != null) return answer(exchange, 200, number)
        send(exchange, Scripted(404, body = """{"code":"booking_not_found","reference":"$reference"}"""))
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

            Behaviour.ANSWER_UNREADABLY -> {
                send(exchange, Scripted(201, "text/html", "<html>thank you</html>"))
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
    ) = send(exchange, Scripted(status, body = number?.let { "{\"number\":\"$it\"}" }.orEmpty()))

    private fun send(
        exchange: HttpExchange,
        answer: Scripted,
    ) {
        val body = answer.body.toByteArray()
        if (body.isNotEmpty()) exchange.responseHeaders.add("Content-Type", answer.type)
        exchange.sendResponseHeaders(answer.status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) exchange.responseBody.write(body)
    }

    override fun close() = server.stop(0)
}
