package com.eolentislabs.eolent.kafka

import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.config.SaslConfigs
import org.apache.kafka.common.config.SslConfigs
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringSerializer
import java.util.concurrent.TimeUnit

/** Writes one record and returns when the broker has it; the job's retries handle a failure. */
internal fun interface KafkaSender {
    fun send(
        topic: String,
        key: String,
        value: ByteArray,
    )
}

/** What producer and consumer need to connect. [password] is only used with SASL. */
internal fun connection(
    properties: KafkaProperties,
    password: String?,
): MutableMap<String, Any> {
    val config =
        mutableMapOf<String, Any>(
            CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG to checkNotNull(properties.brokers) { "eolent.kafka.brokers is not set." },
            CommonClientConfigs.SECURITY_PROTOCOL_CONFIG to checkNotNull(properties.protocol),
        )
    if (!properties.sslCaLocation.isNullOrBlank()) {
        config[SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG] = "PEM"
        config[SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG] = properties.sslCaLocation
    }
    if (properties.usesSasl) {
        val mechanism = checkNotNull(properties.mechanism)
        val module =
            if (mechanism == "PLAIN") {
                "org.apache.kafka.common.security.plain.PlainLoginModule"
            } else {
                "org.apache.kafka.common.security.scram.ScramLoginModule"
            }
        config[SaslConfigs.SASL_MECHANISM] = mechanism
        config[SaslConfigs.SASL_JAAS_CONFIG] =
            "$module required username=${quoted(properties.saslUsername.orEmpty())} password=${quoted(password.orEmpty())};"
    }
    return config
}

private fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** One producer for the process, made at the first send and again when the password changed. */
internal class ClientKafkaSender(
    private val properties: KafkaProperties,
    private val password: () -> String?,
) : KafkaSender,
    AutoCloseable {
    private var producer: KafkaProducer<String, ByteArray>? = null
    private var madeWith: String? = null

    override fun send(
        topic: String,
        key: String,
        value: ByteArray,
    ) {
        val record = ProducerRecord(topic, key, value)
        record.headers().add("content-type", "application/cloudevents+json".toByteArray())
        producer().send(record).get(properties.sendTimeout.toMillis(), TimeUnit.MILLISECONDS)
    }

    @Synchronized
    private fun producer(): KafkaProducer<String, ByteArray> {
        val current = if (properties.usesSasl) password() else null
        producer?.let { if (madeWith == current) return it }
        close()
        val timeout = properties.sendTimeout.toMillis().toInt()
        val config = connection(properties, current)
        config[ProducerConfig.ACKS_CONFIG] = "all"
        config[ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG] = true
        config[ProducerConfig.LINGER_MS_CONFIG] = 0
        config[ProducerConfig.MAX_BLOCK_MS_CONFIG] = timeout.toLong()
        config[ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG] = timeout
        config[ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG] = timeout
        madeWith = current
        return KafkaProducer(config, StringSerializer(), ByteArraySerializer()).also { producer = it }
    }

    @Synchronized
    override fun close() {
        producer?.close()
        producer = null
    }
}
