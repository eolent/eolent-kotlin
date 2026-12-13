package com.eolentislabs.eolent.tenants.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentTenantSeedsAutoConfiguration
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantSeeds
import com.eolentislabs.eolent.tenants.application.ActiveTenants
import com.eolentislabs.eolent.tenants.application.ReservedSlugs
import com.eolentislabs.eolent.tenants.application.TenantCacheInvalidator
import com.eolentislabs.eolent.tenants.application.TenantProvisioner
import com.eolentislabs.eolent.tenants.application.TenantQueries
import com.eolentislabs.eolent.tenants.application.TenantSeed
import com.eolentislabs.eolent.tenants.application.TenantSeedsOfNewTenants
import com.eolentislabs.eolent.tenants.application.TenantService
import com.eolentislabs.eolent.tenants.application.TenantStores
import com.eolentislabs.eolent.tenants.application.TenantsOptions
import com.eolentislabs.eolent.tenants.infrastructure.CachedTenantDirectory
import com.eolentislabs.eolent.tenants.infrastructure.JdbcPendingAdministratorStore
import com.eolentislabs.eolent.tenants.infrastructure.JdbcReleasedSlugStore
import com.eolentislabs.eolent.tenants.infrastructure.JdbcTenantStore
import com.eolentislabs.eolent.tenants.infrastructure.TenantDataCheck
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.util.Locale
import java.util.UUID
import javax.sql.DataSource

/** Settings of the tenants module (`eolent.tenants.*`). */
@ConfigurationProperties("eolent.tenants")
public data class TenantsProperties(
    val directoryCacheDuration: Duration = TenantsOptions().directoryCacheDuration,
    val slugReuseCooldown: Duration? = null,
    val pendingAdministratorLifetime: Duration = TenantsOptions().pendingAdministratorLifetime,
    /** Tenants the deployment must have, created at startup when missing. */
    val seed: List<Seed> = emptyList(),
) {
    public data class Seed(
        val id: UUID? = null,
        val slug: String = "",
        val name: String = "",
        val administratorEmail: String? = null,
    )
}

/**
 * The tenants module: its tables, the tenant directory that tenant resolution reads (unless the host declares a
 * `TenantDirectory` of its own), the use cases and the operations. The tenants of `eolent.tenants.seed` are created at
 * startup when they are missing.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class, EolentTenantSeedsAutoConfiguration::class])
@EnableConfigurationProperties(TenantsProperties::class)
@Import(TenantsController::class)
public class TenantsAutoConfiguration {
    @Bean
    public fun eolentTenantsSchema(): ModuleSchema = ModuleSchema("tenants")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantsOptions(properties: TenantsProperties): TenantsOptions =
        TenantsOptions(properties.directoryCacheDuration, properties.slugReuseCooldown, properties.pendingAdministratorLifetime)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantStores(
        dataSource: DataSource,
        schema: EolentSchema,
    ): TenantStores {
        val jdbc = JdbcClient.create(dataSource)
        return TenantStores(
            JdbcTenantStore(jdbc, schema.vendor),
            JdbcReleasedSlugStore(jdbc, schema.vendor),
            JdbcPendingAdministratorStore(jdbc, schema.vendor),
        )
    }

    /** The targets of `perTenant` jobs. */
    @Bean
    @ConditionalOnMissingBean(ActiveTenantList::class)
    public fun eolentActiveTenants(stores: TenantStores): ActiveTenants = ActiveTenants(stores.tenants)

    @Bean
    @ConditionalOnMissingBean(TenantDirectory::class)
    public fun eolentTenantDirectory(
        stores: TenantStores,
        options: TenantsOptions,
        clock: ObjectProvider<Clock>,
    ): CachedTenantDirectory = CachedTenantDirectory(stores.tenants, options, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantService(
        stores: TenantStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        tenancy: ObjectProvider<TenancyOptions>,
        directory: ObjectProvider<CachedTenantDirectory>,
        options: TenantsOptions,
        audit: ObjectProvider<AuditTrail>,
    ): TenantService {
        val reserved =
            tenancy
                .getIfAvailable { TenancyOptions() }
                .reservedLabels
                .map { it.lowercase(Locale.ROOT) }
                .toSet()
        return TenantService(
            stores,
            unitOfWork,
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            ReservedSlugs { it in reserved },
            directory.ifAvailable ?: TenantCacheInvalidator.NONE,
            options,
            audit.ifAvailable,
        )
    }

    /** The reads, and the tenants module's contracts for others: TenantLookup and TenantAdministratorHandover. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantQueries(
        stores: TenantStores,
        clock: ObjectProvider<Clock>,
        options: TenantsOptions,
    ): TenantQueries = TenantQueries(stores, clock.getIfAvailable { Clock.systemUTC() }, options)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantProvisioner(
        service: TenantService,
        stores: TenantStores,
    ): TenantProvisioner = TenantProvisioner(service, stores.tenants)

    /** The modules' tenant seeds (the kernel's TenantSeed beans) run in each new tenant, from its creation event. */
    @Bean
    public fun eolentTenantSeedsOfNewTenants(seeds: TenantSeeds): TenantSeedsOfNewTenants = TenantSeedsOfNewTenants(seeds)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantDataCheck(
        dataSource: DataSource,
        schema: EolentSchema,
    ): TenantDataCheck = TenantDataCheck(dataSource, schema.vendor)

    // Before the kernel's run of the tenant seeds at the start (an Ordered runner), which then finds these tenants.
    @Bean
    public fun eolentTenantsSeed(
        provisioner: TenantProvisioner,
        properties: TenantsProperties,
        check: TenantDataCheck,
    ): ApplicationRunner =
        object : ApplicationRunner, Ordered {
            override fun run(args: ApplicationArguments) {
                properties.seed.forEach { provisioner.ensure(TenantSeed(it.id, it.slug, it.name, it.administratorEmail)) }
                warnOfUnknownTenants(check)
            }

            override fun getOrder(): Int = EolentTenantSeedsAutoConfiguration.START_ORDER - 1
        }
}

private val log = LoggerFactory.getLogger(TenantsAutoConfiguration::class.java)

/**
 * A database moved from `single` to `multi` keeps its rows under the former built-in tenant's id. A seed with another id
 * creates an empty second tenant and leaves the data where nobody can reach it: say so, but do not stop.
 */
private fun warnOfUnknownTenants(check: TenantDataCheck) {
    val unknown =
        try {
            check.unknownTenantIds()
        } catch (failure: DataAccessException) {
            log.warn("Could not check the tenant ids of the data; the start continues: {}", failure.message)
            return
        } catch (failure: SQLException) {
            log.warn("Could not check the tenant ids of the data; the start continues: {}", failure.message)
            return
        }
    if (unknown.isNotEmpty()) {
        log.warn(
            "The database holds data under tenant id {} that is not a tenant of the tenants module. If the deployment was " +
                "moved from single to multi, eolent.tenants.seed[n].id (SEED_0_ID in a generated deploy/.env) must be " +
                "that id; a seed with another id creates an empty second tenant and the data stays unreachable.",
            unknown.joinToString(", "),
        )
    }
}
