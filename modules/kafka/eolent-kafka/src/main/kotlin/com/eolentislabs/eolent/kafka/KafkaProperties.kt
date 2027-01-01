package com.eolentislabs.eolent.kafka

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.util.UUID

/** A topic that is read: either [trusted] (it speaks for any tenant) or one [tenant] that it speaks for. */
public data class KafkaTopicIn(
    val name: String = "",
    val trusted: Boolean = false,
    val tenant: UUID? = null,
)

/**
 * `eolent.kafka.*` (hub `spec/kafka.md` section 1): the deployment's configuration, never a tenant's. The SASL password is
 * the global secret setting `Kafka.Sasl.Password`.
 */
@ConfigurationProperties("eolent.kafka")
public data class KafkaProperties(
    /** The addresses to connect to, `host:port` separated by commas. */
    val brokers: String? = null,
    /** `SSL`, `SASL_SSL`, `PLAINTEXT` or `SASL_PLAINTEXT`; without TLS only outside production. */
    val securityProtocol: String = "SSL",
    /** `PLAIN`, `SCRAM-SHA-256` or `SCRAM-SHA-512`, with a SASL protocol. */
    val saslMechanism: String = "SCRAM-SHA-512",
    val saslUsername: String? = null,
    /** A PEM file with the certificates the brokers' certificate is checked against, when not the system's. */
    val sslCaLocation: String? = null,
    /** The one topic the application writes to. */
    val topicOut: String? = null,
    /** The types written: exact names, or a prefix ending `.*`. */
    val eventTypes: List<String> = emptyList(),
    val topicsIn: List<KafkaTopicIn> = emptyList(),
    /** The name under which the application reads. */
    val consumerGroup: String? = null,
    val maxMessageBytes: Int = DEFAULT_MAX_BYTES,
    /** How long a repeat of `source` and `id` has no effect. */
    val deduplicationWindow: Duration = Duration.ofDays(DEFAULT_WINDOW_DAYS),
    val sendTimeout: Duration = Duration.ofSeconds(DEFAULT_SEND_SECONDS),
) {
    public val writes: Boolean get() = !topicOut.isNullOrBlank()

    /** `securityProtocol` as the client names it, whatever its case and underscores. */
    public val protocol: String? get() = PROTOCOLS[plain(securityProtocol)]

    public val mechanism: String? get() = MECHANISMS[plain(saslMechanism)]

    public val usesSasl: Boolean get() = protocol?.startsWith("SASL") == true

    public val isPlaintext: Boolean get() = protocol?.endsWith("PLAINTEXT") == true

    /** Whether an event of [type] is written to the topic. */
    public fun chooses(type: String): Boolean = eventTypes.any { if (it.endsWith(".*")) type.startsWith(it.dropLast(1)) else type == it }

    /** What is inconsistent; an application with a problem does not start. */
    public fun problems(): List<String> = connectionProblems() + topicProblems()

    private fun connectionProblems(): List<String> =
        listOfNotNull(
            "brokers are needed to write or read a topic".takeIf { (writes || topicsIn.isNotEmpty()) && brokers.isNullOrBlank() },
            "security-protocol is SSL, SASL_SSL, PLAINTEXT or SASL_PLAINTEXT".takeIf { protocol == null },
            "sasl-mechanism is PLAIN, SCRAM-SHA-256 or SCRAM-SHA-512".takeIf { usesSasl && mechanism == null },
            "sasl-username is needed with SASL".takeIf { usesSasl && saslUsername.isNullOrBlank() },
            "max-message-bytes, deduplication-window and send-timeout are positive".takeIf {
                maxMessageBytes <= 0 || !deduplicationWindow.isPositive || !sendTimeout.isPositive
            },
        )

    private fun topicProblems(): List<String> {
        val everything = eventTypes.isEmpty() || eventTypes.any { it.isBlank() || it == "*" || it == ".*" }
        return listOfNotNull(
            "event-types names what is written with topic-out: exact names or prefixes ending \".*\"; there is no \"everything\""
                .takeIf { writes && everything },
            "consumer-group is needed to read a topic".takeIf { topicsIn.isNotEmpty() && consumerGroup.isNullOrBlank() },
            "a topic in needs a name".takeIf { topicsIn.any { it.name.isBlank() } },
            "a topic in is listed once".takeIf { topicsIn.map { it.name }.distinct().size != topicsIn.size },
            "the topic out is not read".takeIf { writes && topicsIn.any { it.name == topicOut } },
        ) +
            topicsIn
                .filter { it.trusted == (it.tenant != null) }
                .map { "the topic \"${it.name}\" is either trusted or speaks for one tenant (its id)" }
    }

    private companion object {
        const val DEFAULT_MAX_BYTES = 262_144
        const val DEFAULT_WINDOW_DAYS = 7L
        const val DEFAULT_SEND_SECONDS = 30L
        val PROTOCOLS = listOf("SSL", "SASL_SSL", "PLAINTEXT", "SASL_PLAINTEXT").associateBy { plain(it) }
        val MECHANISMS = listOf("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512").associateBy { plain(it) }

        fun plain(value: String): String = value.filter { it.isLetterOrDigit() }.uppercase()
    }
}
