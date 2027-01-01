package com.eolentislabs.eolent.jobs.api

import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

val TENANT_A = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
val TENANT_B = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")
val USER_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), TENANT_A.id)
val USER_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), TENANT_B.id)
val OPERATOR = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-00000000000c"), null)

private val TENANT_PERMISSIONS =
    setOf("Jobs.Runs.Read", "Jobs.Schedules.Manage", "Jobs.Calendars.Manage", "Widgets.Jobs.Run").map(::PermissionName).toSet()
private val HOST_PERMISSIONS =
    setOf(
        "Jobs.HostRuns.Read",
        "Jobs.HostSchedules.Manage",
        "Widgets.HostJobs.Run",
    ).map(::PermissionName).toSet()

/** What the test jobs saw: "<job> <tenant> <attempt> <x-component> <x-jobRun>". */
object Seen {
    val lines = ConcurrentLinkedQueue<String>()

    @Volatile var slowRelease = CountDownLatch(0)

    @Volatile var laterSucceeds = false
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class JobsTestApplication {
    @Bean
    open fun tenants(): TenantDirectory =
        object : TenantDirectory {
            override fun findById(id: UUID) = listOf(TENANT_A, TENANT_B).firstOrNull { it.id == id }

            override fun findBySlug(slug: String) = listOf(TENANT_A, TENANT_B).firstOrNull { it.slug == slug }
        }

    @Bean
    open fun activeTenants(): ActiveTenantList = ActiveTenantList { listOf(TENANT_A.id, TENANT_B.id) }

    @Bean
    open fun grants(): RoleGrants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> = if (principalId == USER_A.id || principalId == USER_B.id) TENANT_PERMISSIONS else emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID): Set<PermissionName> =
                if (principalId ==
                    OPERATOR.id
                ) {
                    HOST_PERMISSIONS
                } else {
                    emptySet()
                }

            override fun isHostAdministrator(principalId: UUID) = false
        }

    private fun recording(name: String) =
        EolentJob { context ->
            val component = SystemComponent.current?.extensions.orEmpty()
            Seen.lines += "$name ${TenantContext.currentTenantId} ${context.attempt} ${component["x-component"]} ${component["x-jobRun"]}"
        }

    @Bean
    open fun touch(): JobRegistration = JobRegistration("Widgets.Jobs.Touch", recording("Widgets.Jobs.Touch"))

    @Bean
    open fun slow(): JobRegistration = JobRegistration("Widgets.Jobs.Slow", EolentJob { Seen.slowRelease.await(10, TimeUnit.SECONDS) })

    @Bean
    open fun fail(): JobRegistration =
        JobRegistration(
            "Widgets.Jobs.Fail",
            EolentJob {
                throw IllegalStateException("The bank did not answer.")
            },
        )

    @Bean
    open fun restricted(): JobRegistration = JobRegistration("Widgets.Jobs.Restricted", recording("Widgets.Jobs.Restricted"))

    @Bean
    open fun daily(): JobRegistration = JobRegistration("Widgets.Jobs.Daily", recording("Widgets.Jobs.Daily"))

    /**
     * A queued job: a key that starts with `fail` fails, one that starts with `later` fails until [Seen.laterSucceeds], and
     * `chain` adds another entry. It takes [JobEntries], so the code of a job can add entries.
     */
    @Bean
    open fun queue(
        entries: JobEntries,
        unitOfWork: UnitOfWork,
    ): JobRegistration =
        JobRegistration(
            "Widgets.Jobs.Queue",
            EolentJob { context ->
                val key = context.key.orEmpty()
                check(!key.startsWith("fail") && !(key.startsWith("later") && !Seen.laterSucceeds)) { "The entry fails." }
                if (key == "chain") unitOfWork.run { entries.add("Widgets.Jobs.Queue", "chained") }
                Seen.lines += "queue ${TenantContext.currentTenantId} $key"
            },
        )

    @Bean
    open fun hostTouch(): JobRegistration = JobRegistration("Widgets.Jobs.HostTouch", recording("Widgets.Jobs.HostTouch"))
}

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...); one container for the whole run. */
object TestDatabase {
    private val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> = if (image.startsWith("mysql:")) MySQLContainer(image) else PostgreSQLContainer(image)
        db.also { it.start() }
    }

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.jpa.open-in-view") { "false" }
        registry.add("eolent.data.outbox.dispatch") { "false" }
    }
}
