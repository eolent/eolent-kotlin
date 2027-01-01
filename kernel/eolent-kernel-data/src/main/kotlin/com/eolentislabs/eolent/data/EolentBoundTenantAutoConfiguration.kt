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
import org.springframework.boot.logging.LogLevel
import org.springframework.boot.logging.LoggingSystem
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment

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
        environment: Environment,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            modules.ifAvailable { BoundTenants.require(it, provider) }
            factory.ifAvailable {
                requireBoundMappings(it)
                if (boundClasses(it).isNotEmpty()) keepRefusedValuesOutOfTheLog(environment)
            }
        }

    /** `/health/ready` also asks that the bound tenants exist and that the bound tables are as their classes say. */
    @Bean
    public fun eolentBoundTableReadiness(
        modules: ObjectProvider<ModuleSet>,
        provider: BoundTenantProvider,
        tenants: ObjectProvider<TenantDirectory>,
        factory: ObjectProvider<EntityManagerFactory>,
    ): DataReadiness =
        BoundTableReadiness(
            { modules.ifAvailable },
            provider,
            { tenants.ifAvailable },
            { factory.ifAvailable },
        )
}

internal fun boundClasses(factory: EntityManagerFactory): List<Class<*>> =
    factory.metamodel.entities
        .mapNotNull { it.javaType }
        .filter { BoundTenantEntity::class.java.isAssignableFrom(it) }

private const val SQL_ERRORS = "org.hibernate.orm.jdbc.error"

// Hibernate logs a failed statement's database message as a warning, and a rule of the other application may quote the
// values that were sent (spec/error-format.md section 4b). An application that sets the level itself keeps it.
private fun keepRefusedValuesOutOfTheLog(environment: Environment) {
    if (environment.getProperty("logging.level.$SQL_ERRORS") != null) return
    LoggingSystem.get(EolentBoundTenantAutoConfiguration::class.java.classLoader).setLogLevel(SQL_ERRORS, LogLevel.ERROR)
}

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
