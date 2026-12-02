package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.identity.application.IdentityRoleGrants
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.application.RoleAssignments
import com.eolentislabs.eolent.identity.application.RoleQueries
import com.eolentislabs.eolent.identity.application.RoleService
import com.eolentislabs.eolent.identity.application.TenantAdministratorInvitations
import com.eolentislabs.eolent.identity.application.TenantCreatedSubscriber
import com.eolentislabs.eolent.identity.application.UserQueries
import com.eolentislabs.eolent.identity.application.UserRules
import com.eolentislabs.eolent.identity.application.UserService
import com.eolentislabs.eolent.identity.infrastructure.JdbcPrincipalStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleAssignmentStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleGrantStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleStore
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorHandover
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource

/**
 * The identity module: the roles of the tenants with their grants, the [RoleGrants] of the permission checks (unless the
 * host declares its own), the administrator role every new tenant gets, `GET /api/v1/me/access` and the permissions a
 * role may be granted.
 */
@AutoConfiguration(before = [EolentUnitOfWorkAutoConfiguration::class])
@Import(
    RolesController::class,
    AccessController::class,
    UsersController::class,
    TenantAdministratorsController::class,
    IdentityUsersConfiguration::class,
)
@EnableConfigurationProperties(IdentityProperties::class)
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
            JdbcPrincipalStore(jdbc, schema.vendor),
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
        assignments: RoleAssignments,
        handover: TenantAdministratorHandover,
        unitOfWork: UnitOfWork,
    ): TenantCreatedSubscriber = TenantCreatedSubscriber(roles, assignments, handover, unitOfWork)
}

/** The users of the identity module: invitations, role assignments, the first administrators and the seed. */
@Configuration(proxyBeanMethods = false)
public class IdentityUsersConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentUserRules(
        stores: IdentityStores,
        roles: RoleQueries,
        clock: ObjectProvider<Clock>,
        audit: ObjectProvider<AuditTrail>,
    ): UserRules = UserRules(stores, roles, clock.getIfAvailable { Clock.systemUTC() }, audit.ifAvailable)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentUserService(
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        rules: UserRules,
    ): UserService = UserService(stores, unitOfWork, ids, rules)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentRoleAssignments(
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        rules: UserRules,
        roles: RoleService,
        modules: ModuleSet,
    ): RoleAssignments = RoleAssignments(stores, unitOfWork, ids, rules, roles, modules.permissions)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentUserQueries(stores: IdentityStores): UserQueries = UserQueries(stores)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantAdministratorInvitations(
        tenants: TenantLookup,
        assignments: RoleAssignments,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
    ): TenantAdministratorInvitations = TenantAdministratorInvitations(tenants, assignments, unitOfWork, audit.ifAvailable)

    /**
     * The users of `eolent.identity.seed`, registered at startup: for development, tests and samples only. A host whose
     * active profiles include `production` or `prod` refuses to start with a seed.
     */
    @Bean
    public fun eolentIdentitySeed(
        properties: IdentityProperties,
        assignments: RoleAssignments,
        environment: Environment,
    ): ApplicationRunner =
        ApplicationRunner {
            if (properties.seed.isEmpty()) return@ApplicationRunner
            check(!environment.acceptsProfiles(Profiles.of("production", "prod"))) {
                "eolent.identity.seed is for development and tests: a production host does not start with it."
            }
            properties.seed.forEach { seed ->
                TenantContext.inTenant(seed.tenantId) {
                    assignments.seed(seed.principalId, seed.email, seed.administrator, seed.permissions)
                }
            }
        }
}

/** The settings of the identity module (`eolent.identity`). */
@ConfigurationProperties("eolent.identity")
public data class IdentityProperties(
    /** Users registered at startup with their grants: development, tests and samples only. */
    val seed: List<Seed> = emptyList(),
) {
    /** A seeded user: an active user of [tenantId] with the id [principalId], an administrator or holding [permissions]. */
    public data class Seed(
        val tenantId: UUID,
        val principalId: UUID,
        val email: String,
        val administrator: Boolean = false,
        val permissions: List<String> = emptyList(),
    )
}
