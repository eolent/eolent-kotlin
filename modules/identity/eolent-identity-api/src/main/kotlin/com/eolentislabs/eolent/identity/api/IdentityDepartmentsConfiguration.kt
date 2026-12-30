package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.identity.application.DepartmentMemberStore
import com.eolentislabs.eolent.identity.application.DepartmentMembershipCache
import com.eolentislabs.eolent.identity.application.DepartmentQueries
import com.eolentislabs.eolent.identity.application.DepartmentService
import com.eolentislabs.eolent.identity.application.DepartmentStore
import com.eolentislabs.eolent.identity.application.IdentityDepartmentMembership
import com.eolentislabs.eolent.identity.application.IdentityDepartmentNames
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.infrastructure.JdbcDepartmentMemberStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcDepartmentStore
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.DepartmentNames
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import javax.sql.DataSource

/** The departments of the identity module (hub ADR 0034) and the kernel's view of them. */
@Configuration(proxyBeanMethods = false)
public class IdentityDepartmentsConfiguration {
    /** The departments of the tenants, on plain JDBC. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentDepartmentStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): DepartmentStore = JdbcDepartmentStore(JdbcClient.create(dataSource), schema.vendor)

    /** Who belongs to them, on plain JDBC. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentDepartmentMemberStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): DepartmentMemberStore = JdbcDepartmentMemberStore(JdbcClient.create(dataSource), schema.vendor)

    /** The departments of each person, kept for at most 30 seconds. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentDepartmentMembershipCache(clock: ObjectProvider<Clock>): DepartmentMembershipCache =
        DepartmentMembershipCache(clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentDepartmentQueries(
        departments: DepartmentStore,
        members: DepartmentMemberStore,
        stores: IdentityStores,
    ): DepartmentQueries = DepartmentQueries(departments, members, stores)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentDepartmentService(
        departments: DepartmentStore,
        members: DepartmentMemberStore,
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        cache: DepartmentMembershipCache,
        audit: ObjectProvider<AuditTrail>,
    ): DepartmentService =
        DepartmentService(
            departments,
            members,
            stores,
            unitOfWork,
            ids,
            clock.getIfAvailable { Clock.systemUTC() },
            cache,
            audit.ifAvailable,
        )

    /** What the kernel's record scope asks for the departments of the person who makes a request (hub ADR 0034). */
    @Bean
    @ConditionalOnMissingBean(DepartmentMembership::class)
    public fun eolentDepartmentMembership(
        members: DepartmentMemberStore,
        cache: DepartmentMembershipCache,
        departments: DepartmentStore,
    ): DepartmentMembership = IdentityDepartmentMembership(members, cache, departments)

    /** How an import names a department (hub spec/import.md section 4). */
    @Bean
    @ConditionalOnMissingBean(DepartmentNames::class)
    public fun eolentDepartmentNames(departments: DepartmentStore): DepartmentNames = IdentityDepartmentNames(departments)
}
