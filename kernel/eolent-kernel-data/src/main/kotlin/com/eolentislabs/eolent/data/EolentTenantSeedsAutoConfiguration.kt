package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantSeed
import com.eolentislabs.eolent.kernel.tenancy.TenantSeeds
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import javax.sql.DataSource

/**
 * The modules' [TenantSeed] beans, as [TenantSeeds]. At every start they run in every tenant of the deployment (the fixed
 * tenant of a single-tenant deployment, else each tenant of the [ActiveTenantList] the tenants module provides), so a tenant that existed
 * before a module was installed gets its data too; the tenants module runs them for a new tenant when it is created.
 * A migrate-only start exits before application runners, so it runs none.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class])
@ConditionalOnBean(DataSource::class, EntityManagerFactory::class)
public class EolentTenantSeedsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantSeeds(seeds: ObjectProvider<TenantSeed>): TenantSeeds = TenantSeeds(seeds.orderedStream().toList())

    /**
     * Last of the application runners (an [Ordered] runner, so the order holds whatever declares it), so the tenants that
     * runners create (eolent.tenants.seed) are there. A tenant whose seeds fail is logged and skipped: the host starts,
     * and the next start tries that tenant again.
     */
    @Bean
    public fun eolentTenantSeedsAtStart(
        seeds: TenantSeeds,
        tenancy: ObjectProvider<TenancyOptions>,
        active: ObjectProvider<ActiveTenantList>,
    ): ApplicationRunner = SeedsAtStart(seeds, tenancy, active)

    private class SeedsAtStart(
        private val seeds: TenantSeeds,
        private val tenancy: ObjectProvider<TenancyOptions>,
        private val active: ObjectProvider<ActiveTenantList>,
    ) : ApplicationRunner,
        Ordered {
        private val logger: System.Logger = System.getLogger(EolentTenantSeedsAutoConfiguration::class.java.name)

        override fun run(args: ApplicationArguments) {
            seeds.ensureAll(tenancy.ifAvailable?.builtInTenantId, active.ifAvailable).forEach { (tenant, failure) ->
                logger.log(System.Logger.Level.WARNING, "The tenant seeds failed in tenant $tenant; the next start tries again.", failure)
            }
        }

        override fun getOrder(): Int = START_ORDER
    }

    public companion object {
        /** The order of the start's run of the seeds: after every runner with a lower order (the tenants module's seed). */
        public const val START_ORDER: Int = Ordered.LOWEST_PRECEDENCE
    }
}
