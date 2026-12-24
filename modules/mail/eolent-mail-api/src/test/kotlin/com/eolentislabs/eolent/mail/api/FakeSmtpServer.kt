package com.eolentislabs.eolent.mail.api

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** A message the fake relay accepted. [encrypted] is true when it arrived after STARTTLS. */
class CaughtMail(
    val from: String,
    val recipients: List<String>,
    val data: String,
    val encrypted: Boolean,
    val authenticatedAs: String?,
)

/** A throwaway keystore with a self-signed certificate for `localhost` and 127.0.0.1, made with the JDK's keytool. */
class TestCertificate(
    folder: Path,
    san: String = "dns:localhost,ip:127.0.0.1",
) {
    val keyStore: Path = folder.resolve("relay.p12")
    val pem: Path = folder.resolve("relay.pem")

    init {
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        run(
            keytool,
            "-genkeypair",
            "-alias",
            "relay",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "2",
            "-dname",
            "CN=localhost",
            "-ext",
            "SAN=$san",
            "-keystore",
            keyStore.toString(),
            "-storetype",
            "PKCS12",
            "-storepass",
            PASSWORD,
        )
        val exported = run(keytool, "-exportcert", "-rfc", "-alias", "relay", "-keystore", keyStore.toString(), "-storepass", PASSWORD)
        Files.writeString(pem, exported)
    }

    fun sslContext(): SSLContext {
        val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(keyStore).use { load(it, PASSWORD.toCharArray()) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASSWORD.toCharArray()) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { "keytool failed: $output" }
        return output
    }

    private companion object {
        const val PASSWORD = "changeit"
    }
}

/**
 * A small SMTP relay on the loopback for the tests: it can offer STARTTLS (with [tls]), asks for AUTH PLAIN when
 * [credentials] is set, and answers MAIL FROM with [rejectWith] when that is set. It keeps what it accepted.
 */
class FakeSmtpServer(
    private val tls: SSLContext? = null,
    private val credentials: Pair<String, String>? = null,
    @Volatile var rejectWith: String? = null,
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    val port: Int get() = server.localPort
    val caught = ConcurrentLinkedQueue<CaughtMail>()
    val connections =
        java.util.concurrent.atomic
            .AtomicInteger()

    /** What the relay read from clients before TLS (or all of it, with no TLS): to see that nothing secret went in clear. */
    val clearText = ConcurrentLinkedQueue<String>()

    init {
        executor.submit {
            while (!server.isClosed) {
                val socket =
                    try {
                        server.accept()
                    } catch (_: java.io.IOException) {
                        return@submit
                    }
                connections.incrementAndGet()
                executor.submit { serve(socket) }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ComplexCondition") // a protocol state machine, test only
    private fun serve(plain: Socket) {
        var socket = plain
        var input: InputStream = BufferedInputStream(socket.getInputStream())
        var output: OutputStream = socket.getOutputStream()
        var encrypted = false
        var from = ""
        var user: String? = null
        val recipients = mutableListOf<String>()

        fun reply(line: String) {
            output.write("$line\r\n".toByteArray())
            output.flush()
        }
        try {
            reply("220 fake ESMTP")
            while (true) {
                val line = readLine(input) ?: return
                if (!encrypted) clearText += line
                val verb = line.take(VERB).uppercase()
                when {
                    verb == "EHLO" || verb == "HELO" -> {
                        val extras = mutableListOf<String>()
                        if (tls != null && !encrypted) extras += "STARTTLS"
                        if (credentials != null) extras += "AUTH PLAIN"
                        reply("250-fake")
                        extras.forEachIndexed { i, e -> reply((if (i == extras.lastIndex) "250 " else "250-") + e) }
                        if (extras.isEmpty()) reply("250 fake")
                    }

                    verb == "STAR" && tls != null && !encrypted -> {
                        reply("220 go ahead")
                        val upgraded = tls.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
                        upgraded.useClientMode = false
                        upgraded.startHandshake()
                        socket = upgraded
                        input = BufferedInputStream(upgraded.inputStream)
                        output = upgraded.outputStream
                        encrypted = true
                    }

                    verb == "AUTH" -> {
                        val token =
                            String(
                                java.util.Base64
                                    .getDecoder()
                                    .decode(line.substringAfterLast(' ')),
                                Charsets.ISO_8859_1,
                            ).split('\u0000')
                        if (credentials != null && token.size == 3 && token[1] == credentials.first && token[2] == credentials.second) {
                            user = token[1]
                            reply("235 ok")
                        } else {
                            reply("535 no")
                        }
                    }

                    verb == "MAIL" -> {
                        val rejected = rejectWith
                        if (rejected != null) {
                            reply(rejected)
                        } else if (credentials != null && user == null) {
                            reply("530 authenticate first")
                        } else {
                            from = line.substringAfter('<').substringBefore('>')
                            recipients.clear()
                            reply("250 ok")
                        }
                    }

                    verb == "RCPT" -> {
                        recipients += line.substringAfter('<').substringBefore('>')
                        reply("250 ok")
                    }

                    verb == "DATA" -> {
                        reply("354 go")
                        val data = readData(input)
                        caught += CaughtMail(from, recipients.toList(), data, encrypted, user)
                        reply("250 queued")
                    }

                    verb == "QUIT" -> {
                        reply("221 bye")
                        return
                    }

                    else -> {
                        reply("250 ok")
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // A client that gave up (a refused certificate, a timeout) ends its connection.
        } finally {
            try {
                socket.close()
            } catch (_: java.io.IOException) {
                // closed already
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toString(Charsets.UTF_8)
            if (b == '\n'.code) return buffer.toString(Charsets.UTF_8).trimEnd('\r')
            buffer.write(b)
        }
    }

    private fun readData(input: InputStream): String {
        val text = StringBuilder()
        while (true) {
            val line = readLine(input) ?: return text.toString()
            if (line == ".") return text.toString()
            text.append(line.removePrefix(".")).append("\r\n")
        }
    }

    override fun close() {
        server.close()
        executor.shutdownNow()
    }

    private companion object {
        const val VERB = 4
    }
}
