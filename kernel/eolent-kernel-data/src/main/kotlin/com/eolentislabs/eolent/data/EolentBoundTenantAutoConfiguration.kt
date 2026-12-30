package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.DataReadiness
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.BoundTenants
import com.eolentislabs.eolent.kernel.tenancy.ConfiguredBoundTenants
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import jakarta.persistence.EntityManagerFactory
import org.hibernate.annotations.Filter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import javax.sql.DataSource

/** What a module with `boundTenant` entities needs of the data layer (hub ADR 0017). */
@AutoConfiguration(after = [HibernateJpaAutoConfiguration::class])
public class EolentBoundTenantAutoConfiguration {
    /** The setting `eolent.bound-tenants.<module>`; a `BoundTenantProvider` of the application's own wins. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentBoundTenantProvider(
        environment: Environment,
        tenancy: ObjectProvider<TenancyOptions>,
    ): BoundTenantProvider =
        ConfiguredBoundTenants(
            Binder
                .get(environment)
                .bind(ConfiguredBoundTenants.SETTING, Bindable.mapOf(String::class.java, String::class.java))
                .orElseGet { emptyMap() }
                .orEmpty(),
        ) { tenancy.ifAvailable?.builtInTenantId }

    @Bean
    public fun eolentBoundTenantStartCheck(
        modules: ObjectProvider<ModuleSet>,
        provider: BoundTenantProvider,
        factory: ObjectProvider<EntityManagerFactory>,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            modules.ifAvailable { BoundTenants.require(it, provider) }
            factory.ifAvailable { requireBoundMappings(it) }
        }

    /** `/health/ready` also asks that the bound tenants exist and that the bound tables are as their classes say. */
    @Bean
    public fun eolentBoundTableReadiness(
        modules: ObjectProvider<ModuleSet>,
        provider: BoundTenantProvider,
        tenants: ObjectProvider<TenantDirectory>,
        factory: ObjectProvider<EntityManagerFactory>,
        dataSource: ObjectProvider<DataSource>,
    ): DataReadiness =
        BoundTableReadiness(
            { modules.ifAvailable },
            provider,
            { tenants.ifAvailable },
            { factory.ifAvailable },
            { dataSource.ifUnique },
        )
}

internal fun boundClasses(factory: EntityManagerFactory): List<Class<*>> =
    factory.metamodel.entities
        .mapNotNull { it.javaType }
        .filter { BoundTenantEntity::class.java.isAssignableFrom(it) }

// A class whose two names of its module are missing or differ shows nothing: better not to start.
private fun requireBoundMappings(factory: EntityManagerFactory) {
    val wrong =
        boundClasses(factory).filter { type ->
            val module = type.boundModule()
            val condition = type.getAnnotationsByType(Filter::class.java).singleOrNull { it.name == BoundFilters.TENANT }?.condition
            module == null || condition != "'$module' in (:modules)"
        }
    check(wrong.isEmpty()) {
        "A BoundTenantEntity needs @BoundTenant(\"<module>\") and @Filter(name = BoundFilters.TENANT, " +
            "condition = \"'<module>' in (:modules)\"): ${wrong.joinToString { it.name }}."
    }
}
