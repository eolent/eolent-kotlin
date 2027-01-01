package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.web.platform.ReadinessCheck
import com.eolentislabs.eolent.web.platform.ReadinessReasons
import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import org.bson.Document
import org.bson.UuidRepresentation
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val SRV = "mongodb+srv://"

/**
 * The one client of the application. It is not public and nothing hands it out. It is made at the first use: for a
 * `mongodb+srv` address the driver asks the DNS at once, and the application must start without it.
 */
internal class MongoConnection(
    private val uri: String,
    private val database: String,
) : AutoCloseable {
    private var client: MongoClient? = null

    /** Whether the connection is encrypted and the server's certificate is checked. Asks no one. */
    val encrypted: Boolean

    init {
        check(uri.isNotBlank() && database.isNotBlank()) { "MongoDB needs eolent.mongodb.uri and eolent.mongodb.database." }
        val srv = uri.startsWith(SRV)
        // Read without the DNS: the SRV form is checked as the plain one, without the options only it has.
        val plain =
            if (srv) "mongodb://" + uri.removePrefix(SRV).replace(Regex("([?&])(srvMaxHosts|srvServiceName)=[^&]*"), "$1") else uri
        val parsed =
            try {
                ConnectionString(plain)
            } catch (_: RuntimeException) {
                // The driver's own message would quote the connection string, password included.
                throw IllegalStateException("The connection string in eolent.mongodb.uri is not one the MongoDB driver can read.")
            }
        // TLS is the default of the SRV form only. The driver has no option that skips the check of the certificate itself
        // (it ignores tlsAllowInvalidCertificates); tlsInsecure only allows a wrong host name, which this reads.
        encrypted = (parsed.sslEnabled ?: srv) && parsed.sslInvalidHostnameAllowed != true
    }

    @Synchronized
    fun database(): MongoDatabase {
        val current =
            client
                ?: MongoClients
                    .create(
                        MongoClientSettings
                            .builder()
                            .applyConnectionString(ConnectionString(uri))
                            .uuidRepresentation(UuidRepresentation.STANDARD)
                            .build(),
                    ).also { client = it }
        return current.getDatabase(database)
    }

    @Synchronized
    override fun close() {
        client?.close()
    }
}

internal class MongoReadiness(
    private val connection: MongoConnection,
) : ReadinessCheck {
    private val log: System.Logger = System.getLogger(MongoReadiness::class.java.name)

    @Suppress("TooGenericExceptionCaught")
    override fun check(): String? =
        try {
            CompletableFuture
                .supplyAsync({ connection.database().runCommand(Document("ping", 1)) }, { Thread.ofVirtual().start(it) })
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            null
        } catch (exception: Exception) {
            // The kind only: a message of the driver may name servers and users.
            val kind = (exception.cause ?: exception).javaClass.simpleName
            log.log(System.Logger.Level.WARNING, "MongoDB does not answer the readiness check ($kind).")
            ReadinessReasons.MONGODB_UNREACHABLE
        }

    private companion object {
        // Shorter than the time the health endpoint gives all checks, so that the answer names MongoDB.
        const val TIMEOUT_SECONDS = 3L
    }
}
