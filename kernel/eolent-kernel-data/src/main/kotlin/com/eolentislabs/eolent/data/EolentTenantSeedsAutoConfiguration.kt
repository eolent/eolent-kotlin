package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.tenancy.ActiveTenants
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantSeed
import com.eolentislabs.eolent.kernel.tenancy.TenantSeeds
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import javax.sql.DataSource

/**
 * The modules' [TenantSeed] beans, as [TenantSeeds]. At every start they run in every tenant of the deployment (the fixed
 * tenant of a single-tenant deployment, else each tenant the tenants module lists as active), so a tenant that existed
 * before a module was installed gets its data too; the tenants module runs them for a new tenant when it is created.
 * A migrate-only start exits before application runners, so it runs none.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class])
@ConditionalOnBean(DataSource::class, EntityManagerFactory::class)
public class EolentTenantSeedsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantSeeds(seeds: ObjectProvider<TenantSeed>): TenantSeeds = TenantSeeds(seeds.orderedStream().toList())

    /** Last of the application runners, so the tenants that runners create (eolent.tenants.seed) are there. */
    @Bean
    @Order(START_ORDER)
    public fun eolentTenantSeedsAtStart(
        seeds: TenantSeeds,
        tenancy: ObjectProvider<TenancyOptions>,
        active: ObjectProvider<ActiveTenants>,
    ): ApplicationRunner = ApplicationRunner { seeds.ensureAll(tenancy.ifAvailable?.fixedTenantId, active.ifAvailable) }

    public companion object {
        /** The order of the start's run of the seeds: after every runner with a lower order (the tenants module's seed). */
        public const val START_ORDER: Int = Ordered.LOWEST_PRECEDENCE
    }
}
