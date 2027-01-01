package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** hub spec/kafka.md against a real broker and database, with the scheduler, the outbox and the reader running. */
@SpringBootTest(
    classes = [KafkaTestApplication::class],
    properties = [
        "eolent.jwt.secret=a test key of at least thirty-two bytes for HS256",
        "eolent.list.cursor-key=MhlCW2BmdALc7ipKb8csrO3FJX74BmMmS0+t+o1W92o=",
        "eolent.jobs.poll-interval=PT0.1S",
        "eolent.data.outbox.poll-interval=PT0.1S",
        "eolent.kafka.security-protocol=PLAINTEXT",
        "eolent.kafka.topic-out=eolent.out",
        "eolent.kafka.event-types=shop.order.placed",
        "eolent.kafka.consumer-group=kafka-test",
        "eolent.kafka.max-message-bytes=2000",
        "eolent.kafka.topics-in[0].name=partner.trusted",
        "eolent.kafka.topics-in[0].trusted=true",
        "eolent.kafka.topics-in[1].name=partner.alpha",
        "eolent.kafka.topics-in[1].tenant=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10",
    ],
)
class KafkaModuleTest
    @Autowired
    internal constructor(
        private val unitOfWork: UnitOfWork,
        private val intake: KafkaIntake,
        private val pruner: KafkaPruner,
        private val jdbc: JdbcTemplate,
    ) {
        private val mapper = JsonMapper.builder().build()

        private fun awaitUntil(condition: () -> Boolean) {
            val end = System.nanoTime() + Duration.ofSeconds(60).toNanos()
            while (!condition()) {
                check(System.nanoTime() < end) { "Nothing happened in 60 s." }
                Thread.sleep(100)
            }
        }

        private fun message(
            id: String = UUID.randomUUID().toString(),
            tenant: UUID? = TENANT_A.id,
            source: String = "urn:partner:shop",
            type: String = "partner.order.received",
            data: String? = """{"order":"7"}""",
        ): String {
            val tenantid = tenant?.let { ""","tenantid":"$it"""" }.orEmpty()
            val body = data?.let { ""","data":$it""" }.orEmpty()
            return """{"specversion":"1.0","id":"$id","source":"$source","type":"$type"$tenantid$body}"""
        }

        private fun write(
            topic: String,
            vararg values: String,
        ) {
            val config = mapOf<String, Any>("bootstrap.servers" to Containers.broker.bootstrapServers)
            KafkaProducer(config, StringSerializer(), StringSerializer()).use { producer ->
                values.forEach { producer.send(ProducerRecord(topic, it)).get() }
            }
        }

        private fun got(id: String) = Received.messages.filter { it.envelope.subject == id }

        @Test
        fun `a chosen event of a tenant is written to the topic out once, keyed by tenant and subject`() {
            val subject = UUID.randomUUID().toString()
            TenantContext.inTenant(TENANT_A.id) {
                unitOfWork.run { outbox ->
                    outbox.publish("shop.order.cancelled", mapOf("order" to "1"), subject)
                    outbox.publish("shop.order.placed", mapOf("order" to "1"), subject)
                }
            }
            val partition = TopicPartition(Containers.OUT, 0)
            val config = mapOf<String, Any>("bootstrap.servers" to Containers.broker.bootstrapServers)
            KafkaConsumer(config, ByteArrayDeserializer(), ByteArrayDeserializer()).use { consumer ->
                consumer.assign(listOf(partition))
                consumer.seekToBeginning(listOf(partition))
                val records = mutableListOf<org.apache.kafka.clients.consumer.ConsumerRecord<ByteArray, ByteArray>>()
                awaitUntil {
                    records += consumer.poll(Duration.ofMillis(200))
                    records.isNotEmpty()
                }
                records += consumer.poll(Duration.ofSeconds(2))
                val record = records.single()
                assertEquals("${TENANT_A.id}/$subject", String(record.key()))
                assertEquals("application/cloudevents+json", String(record.headers().lastHeader("content-type").value()))
                val event = mapper.readTree(record.value())
                assertEquals("shop.order.placed", event.get("type").stringValue())
                assertEquals(TENANT_A.id.toString(), event.get("tenantid").stringValue())
            }
            awaitUntil { jdbc.queryForObject("select count(*) from eolent_kafka_message where inbound = false", Int::class.java) == 0 }
        }

        @Test
        fun `a message of a topic is handed to the subscribers of its type once, in its tenant, as the system`() {
            val subject = UUID.randomUUID().toString()
            val value = message(id = "ORDER-$subject").dropLast(1) + ""","subject":"$subject","actortype":"user"}"""
            write(Containers.TRUSTED, value, value)
            write(Containers.TRUSTED, message(id = "ORDER-$subject", tenant = TENANT_B.id).dropLast(1) + ""","subject":"$subject"}""")
            awaitUntil { got(subject).size >= 2 }
            Thread.sleep(1000)
            val all = got(subject).sortedBy { it.tenantId.toString() }
            assertEquals(listOf(TENANT_A.id, TENANT_B.id), all.map { it.tenantId })
            val first = all.first()
            assertEquals("system", first.envelope.context.actorType.wireName)
            assertEquals("kafka:partner.trusted", first.component["x-component"])
            assertNotNull(first.component["x-jobRun"])
            assertEquals("urn:partner:shop", first.envelope.source)
        }

        @Test
        fun `a topic of one tenant takes a message without tenantid and refuses another tenant`() {
            val bound = KafkaTopicIn(Containers.BOUND, tenant = TENANT_A.id)
            assertEquals(Intake.Accepted, intake.accept(bound, message(tenant = null).toByteArray()))
            assertEquals(
                Intake.Refused("it names another tenant than the topic's"),
                intake.accept(bound, message(tenant = TENANT_B.id).toByteArray()),
            )
        }

        @Test
        fun `what the rules refuse is not stored`() {
            val trusted = KafkaTopicIn(Containers.TRUSTED, trusted = true)
            val refused =
                listOf(
                    "",
                    "no JSON",
                    "[1]",
                    """{"a":1,"a":2}""",
                    message() + " {}",
                    message().replace("\"1.0\"", "\"0.3\""),
                    message().replace("\"id\"", "\"other\""),
                    message(source = "urn:eolent:module:shop"),
                    message(source = "URN:Eolent:module:shop"),
                    message(source = "urn:eolent%3Amodule%3Ashop"),
                    message(source = "urn%3Aeolent%3Amodule:shop"),
                    message(source = "%55rn:%45olent:module:shop"),
                    // The JSON escape of a letter is decoded by the reader before the rule sees it.
                    message(source = "urn:\\u0065olent:module:shop"),
                    message().dropLast(1) + ""","data_base64":"eyJhIjoxfQ=="}""",
                    message(data = null).dropLast(1) + ""","data_base64":"eyJhIjoxfQ=="}""",
                    message(type = "shop.order.placed"),
                    message(data = "\"text\""),
                    message(data = "5"),
                    message(data = "true"),
                    message(data = "[]"),
                    message(tenant = null),
                    message(tenant = UUID.randomUUID()),
                    message(tenant = SUSPENDED.id),
                    message().replace(TENANT_A.id.toString(), "alpha"),
                    message(data = """{"long":"${"x".repeat(2000)}"}"""),
                )
            val before = stored()
            for (value in refused) {
                assertTrue(intake.accept(trusted, value.toByteArray()) is Intake.Refused, value.take(200))
            }
            assertEquals(before, stored())
        }

        @Test
        fun `a message without data, or with null, has empty data`() {
            for (data in listOf(null, "null")) {
                val subject = UUID.randomUUID().toString()
                write(Containers.TRUSTED, message(data = data).dropLast(1) + ""","subject":"$subject"}""")
                awaitUntil { got(subject).isNotEmpty() }
                assertTrue(
                    got(subject)
                        .single()
                        .envelope.data.isEmpty,
                )
            }
        }

        @Test
        fun `a claim older than the window is removed and the message is taken again, a waiting one is kept`() {
            val trusted = KafkaTopicIn(Containers.TRUSTED, trusted = true)
            val value = message(type = "partner.nobody.listens").toByteArray()
            assertEquals(Intake.Accepted, intake.accept(trusted, value))
            assertEquals(Intake.Repeated, intake.accept(trusted, value))
            val old = java.sql.Timestamp.from(Instant.now().minus(Duration.ofDays(30)))
            jdbc.update("update eolent_kafka_claim set received_at = ?", old)
            pruner.prune()
            assertEquals(0, jdbc.queryForObject("select count(*) from eolent_kafka_claim", Int::class.java))
            awaitUntil { jdbc.queryForObject("select count(*) from eolent_kafka_message where inbound = true", Int::class.java) == 0 }
            assertEquals(Intake.Accepted, intake.accept(trusted, value))
        }

        private fun stored(): Int = checkNotNull(jdbc.queryForObject("select count(*) from eolent_kafka_claim", Int::class.java))

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun containers(registry: DynamicPropertyRegistry) = Containers.register(registry)
        }
    }
