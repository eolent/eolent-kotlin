package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.identity.application.IdentityRoleGrants
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.application.RoleQueries
import com.eolentislabs.eolent.identity.application.RoleService
import com.eolentislabs.eolent.identity.application.TenantCreatedSubscriber
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleAssignmentStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleGrantStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleStore
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import javax.sql.DataSource

/**
 * The identity module: the roles of the tenants with their grants, the [RoleGrants] of the permission checks (unless the
 * host declares its own), the administrator role every new tenant gets, `GET /api/v1/me/access` and the permissions a
 * role may be granted.
 */
@AutoConfiguration(before = [EolentUnitOfWorkAutoConfiguration::class])
@Import(RolesController::class, AccessController::class)
public class IdentityAutoConfiguration {
    @Bean
    public fun eolentIdentitySchema(): ModuleSchema = ModuleSchema("identity")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentIdentityStores(
        dataSource: DataSource,
        schema: EolentSchema,
    ): IdentityStores {
        val jdbc = JdbcClient.create(dataSource)
        return IdentityStores(
            JdbcRoleStore(jdbc, schema.vendor),
            JdbcRoleGrantStore(jdbc, schema.vendor),
            JdbcRoleAssignmentStore(jdbc, schema.vendor),
        )
    }

    @Bean
    @ConditionalOnMissingBean(RoleGrants::class)
    public fun eolentIdentityRoleGrants(stores: IdentityStores): IdentityRoleGrants = IdentityRoleGrants(stores.assignments)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentRoleService(
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        modules: ModuleSet,
        ids: IdGenerator,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): RoleService =
        RoleService(stores, unitOfWork, modules.permissions, ids, clock.getIfAvailable { Clock.systemUTC() }, audit.ifAvailable)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentRoleQueries(
        stores: IdentityStores,
        modules: ModuleSet,
    ): RoleQueries = RoleQueries(stores, modules.permissions)

    @Bean
    public fun eolentIdentityTenantCreated(
        roles: RoleService,
        unitOfWork: UnitOfWork,
    ): TenantCreatedSubscriber = TenantCreatedSubscriber(roles, unitOfWork)
}
