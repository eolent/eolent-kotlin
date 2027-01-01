package com.eolentislabs.eolent.kafka

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
val SUSPENDED = TenantInfo(UUID.fromString("11111111-2222-4333-8444-555555555555"), "gamma", TenantStatus.SUSPENDED, "Gamma")

/** What the test subscriber got: the envelope, the tenant of the scope and the acting component. */
data class Got(
    val envelope: EventEnvelope,
    val tenantId: UUID?,
    val component: Map<String, String>,
)

object Received {
    val messages = ConcurrentLinkedQueue<Got>()
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class KafkaTestApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            private val all = listOf(TENANT_A, TENANT_B, SUSPENDED)

            override fun findById(id: UUID) = all.firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = all.firstOrNull { it.slug == slug }
        }

    @Bean
    open fun activeTenants(): ActiveTenantList = ActiveTenantList { listOf(TENANT_A.id, TENANT_B.id) }

    @Bean
    open fun partnerSubscriber(): EventSubscriber =
        object : EventSubscriber {
            override val eventTypes = setOf("partner.order.received")

            override fun handle(envelope: EventEnvelope) {
                Received.messages +=
                    Got(envelope, TenantContext.currentTenantId, SystemComponent.current?.extensions.orEmpty())
            }
        }
}

/** The broker and the database of this run; one container of each. */
object Containers {
    const val OUT = "eolent.out"
    const val TRUSTED = "partner.trusted"
    const val BOUND = "partner.alpha"

    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val database: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (image.startsWith("mysql:")) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    val broker: KafkaContainer by lazy {
        KafkaContainer("apache/kafka:4.1.1").also { container ->
            container.start()
            Admin.create(mapOf<String, Any>("bootstrap.servers" to container.bootstrapServers)).use { admin ->
                admin.createTopics(listOf(OUT, TRUSTED, BOUND).map { NewTopic(it, 1, 1) }).all().get()
            }
        }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { database.jdbcUrl }
        registry.add("spring.datasource.username") { database.username }
        registry.add("spring.datasource.password") { database.password }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.kafka.brokers") { broker.bootstrapServers }
    }
}
