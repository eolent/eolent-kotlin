package com.eolentislabs.eolent.data

import org.hibernate.cfg.JdbcSettings
import org.hibernate.cfg.MultiTenancySettings
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean

/**
 * Eolent on Hibernate: the current tenant of [com.eolentislabs.eolent.kernel.tenancy.TenantContext] confines every
 * [TenantScopedEntity] ([EolentTenantIdentifierResolver]), and instants are read and written in UTC on every database
 * (on MySQL a `datetime(6)` has no time zone of its own).
 */
@AutoConfiguration(before = [HibernateJpaAutoConfiguration::class])
@ConditionalOnClass(HibernatePropertiesCustomizer::class)
public class EolentDataAutoConfiguration {
    /** Lists [SoftDeletion] among the classes of the persistence unit, so that its filter definition is read (see there). */
    public companion object {
        @Bean
        @JvmStatic
        public fun eolentSoftDeleteManagedTypes(): SoftDeleteManagedTypes = SoftDeleteManagedTypes()
    }

    @Bean
    public fun eolentHibernateProperties(): HibernatePropertiesCustomizer =
        HibernatePropertiesCustomizer { properties ->
            // The application may bring its own resolver, but then it owns the fail-closed rule of TenantColumn.
            properties.putIfAbsent(MultiTenancySettings.MULTI_TENANT_IDENTIFIER_RESOLVER, EolentTenantIdentifierResolver())
            properties.putIfAbsent(JdbcSettings.JDBC_TIME_ZONE, "UTC")
        }
}

/**
 * Adds [SoftDeletion] to the managed types of the application's persistence unit, whatever `@EntityScan` or the
 * application's package says: Hibernate collects `@FilterDef`s from the listed classes before it binds any entity.
 */
public class SoftDeleteManagedTypes : org.springframework.beans.factory.config.BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any {
        if (bean !is org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes) return bean
        val name = SoftDeletion::class.java.name
        if (name in bean.managedClassNames) return bean
        return org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes.of(
            bean.managedClassNames + name,
            bean.managedPackages,
        )
    }
}
