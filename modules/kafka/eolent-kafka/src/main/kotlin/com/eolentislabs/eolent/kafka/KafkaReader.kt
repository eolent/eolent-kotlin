package com.eolentislabs.eolent.kafka

import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.errors.WakeupException
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reads the topics in on a thread of its own. A message's offset is recorded only after it was stored or refused, so
 * nothing is lost when the database or the process stops; a repeat is caught by its claim. The application's start never
 * waits for a broker.
 */
internal class KafkaReader(
    private val properties: KafkaProperties,
    private val password: () -> String?,
    private val intake: KafkaIntake,
    /** Counts a refused message of a topic. */
    private val refused: (String) -> Unit,
    private val retryAfter: Duration = Duration.ofSeconds(RETRY_SECONDS),
) : SmartLifecycle {
    private val logger: System.Logger = System.getLogger(KafkaReader::class.java.name)
    private var thread: Thread? = null

    @Volatile
    private var consumer: KafkaConsumer<ByteArray, ByteArray>? = null

    @Volatile
    private var stopping = CountDownLatch(1)

    override fun start() {
        if (properties.topicsIn.isEmpty() || thread != null) return
        stopping = CountDownLatch(1)
        thread =
            Thread
                .ofPlatform()
                .name("eolent-kafka-reader")
                .daemon(true)
                .start(::run)
    }

    override fun stop() {
        val running = thread ?: return
        stopping.countDown()
        consumer?.wakeup()
        running.join(Duration.ofSeconds(STOP_SECONDS))
        thread = null
    }

    override fun isRunning(): Boolean = thread != null

    private val stopped: Boolean get() = stopping.count == 0L

    private fun pause() {
        stopping.await(retryAfter.toMillis(), TimeUnit.MILLISECONDS)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun run() {
        while (!stopped) {
            try {
                open().use(::read)
            } catch (_: WakeupException) {
                return
            } catch (failure: Exception) {
                logger.log(System.Logger.Level.ERROR, "Reading Kafka stopped and starts again", failure)
                pause()
            } finally {
                consumer = null
            }
        }
    }

    private fun open(): KafkaConsumer<ByteArray, ByteArray> {
        val config = connection(properties, if (properties.usesSasl) password() else null)
        config[ConsumerConfig.GROUP_ID_CONFIG] = checkNotNull(properties.consumerGroup)
        config[ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG] = false
        config[ConsumerConfig.AUTO_OFFSET_RESET_CONFIG] = "earliest"
        config[ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG] = false
        // One at a time: the offset of a message is recorded before the next is read.
        config[ConsumerConfig.MAX_POLL_RECORDS_CONFIG] = 1
        return KafkaConsumer(config, ByteArrayDeserializer(), ByteArrayDeserializer()).also { consumer = it }
    }

    private fun read(consumer: KafkaConsumer<ByteArray, ByteArray>) {
        consumer.subscribe(properties.topicsIn.map { it.name })
        while (!stopped) {
            consumer.poll(POLL).forEach { take(consumer, it) }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun take(
        consumer: KafkaConsumer<ByteArray, ByteArray>,
        record: ConsumerRecord<ByteArray, ByteArray>,
    ) {
        val partition = TopicPartition(record.topic(), record.partition())
        val where = "${record.topic()}[${record.partition()}] offset ${record.offset()}"
        try {
            val outcome = intake.accept(properties.topicsIn.single { it.name == record.topic() }, record.value())
            if (outcome is Intake.Refused) {
                logger.log(System.Logger.Level.WARNING, "Kafka message refused at $where: ${outcome.reason}")
                refused(record.topic())
            }
        } catch (failure: Exception) {
            // Not stored: the same message is read again.
            logger.log(System.Logger.Level.ERROR, "Kafka message at $where could not be stored and is read again", failure)
            pause()
            consumer.seek(partition, record.offset())
            return
        }
        consumer.commitSync(mapOf(partition to OffsetAndMetadata(record.offset() + 1)))
    }

    private companion object {
        val POLL: Duration = Duration.ofMillis(500)
        const val RETRY_SECONDS = 5L
        const val STOP_SECONDS = 10L
    }
}
