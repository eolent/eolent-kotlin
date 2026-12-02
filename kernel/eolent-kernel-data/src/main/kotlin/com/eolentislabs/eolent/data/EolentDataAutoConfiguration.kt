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
    @Bean
    public fun eolentHibernateProperties(): HibernatePropertiesCustomizer =
        HibernatePropertiesCustomizer { properties ->
            // The application may bring its own resolver, but then it owns the fail-closed rule of TenantColumn.
            properties.putIfAbsent(MultiTenancySettings.MULTI_TENANT_IDENTIFIER_RESOLVER, EolentTenantIdentifierResolver())
            properties.putIfAbsent(JdbcSettings.JDBC_TIME_ZONE, "UTC")
        }
}
