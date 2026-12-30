package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

val TENANT = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")

/** An application with the example's beans, the audit and jobs modules and one tenant, on one real database. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(BookingsConfiguration::class)
open class BookingsApp {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = TENANT.takeIf { it.id == id }

            override fun findBySlug(slug: String) = TENANT.takeIf { it.slug == slug }
        }

    @Bean
    open fun activeTenants(): ActiveTenantList = ActiveTenantList { listOf(TENANT.id) }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> = emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...). */
object TestDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    private val vendor = if (image.startsWith("mysql:")) "mysql" else "postgresql"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (vendor == "mysql") MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.flyway.locations") { "classpath:db/bookings/$vendor" }
        registry.add("spring.jpa.open-in-view") { "false" }
        // The tests look at the outbox, and run the job themselves.
        registry.add("eolent.data.outbox.dispatch") { "false" }
        registry.add("eolent.jobs.enabled") { "false" }
        registry.add("eolent.jwt.secret") { "a test key of at least thirty-two bytes for HS256" }
    }
}
