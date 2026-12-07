package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.identity.application.HostAccess
import com.eolentislabs.eolent.identity.application.HostAudit
import com.eolentislabs.eolent.identity.application.HostOperatorEntry
import com.eolentislabs.eolent.identity.application.HostOperatorService
import com.eolentislabs.eolent.identity.application.HostQueries
import com.eolentislabs.eolent.identity.application.HostRoleService
import com.eolentislabs.eolent.identity.application.HostStores
import com.eolentislabs.eolent.identity.application.PrincipalCache
import com.eolentislabs.eolent.identity.application.UserRules
import com.eolentislabs.eolent.identity.infrastructure.JdbcHostGroupRoleStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcHostOperatorStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcHostRoleAssignmentStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcHostRoleGrantStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcHostRoleStore
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.simple.JdbcClient
import javax.sql.DataSource

private const val SEED_ATTEMPTS = 3

/** The host side of the identity module: operators, host roles, the bootstrap of the first operators and the host seed. */
@Configuration(proxyBeanMethods = false)
public class IdentityHostConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostStores(
        dataSource: DataSource,
        schema: EolentSchema,
    ): HostStores {
        val jdbc = JdbcClient.create(dataSource)
        return HostStores(
            JdbcHostOperatorStore(jdbc, schema.vendor),
            JdbcHostRoleStore(jdbc, schema.vendor),
            JdbcHostRoleGrantStore(jdbc, schema.vendor),
            JdbcHostRoleAssignmentStore(jdbc, schema.vendor),
            JdbcHostGroupRoleStore(jdbc, schema.vendor),
        )
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostQueries(
        stores: HostStores,
        modules: ModuleSet,
    ): HostQueries = HostQueries(stores, modules.permissions)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostAudit(
        stores: HostStores,
        queries: HostQueries,
        audit: ObjectProvider<AuditTrail>,
    ): HostAudit = HostAudit(stores, queries, audit.ifAvailable)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostRoleService(
        stores: HostStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        modules: ModuleSet,
        rules: UserRules,
        audit: HostAudit,
    ): HostRoleService = HostRoleService(stores, unitOfWork, ids, modules.permissions, rules, audit)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostOperatorService(
        stores: HostStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        queries: HostQueries,
        rules: UserRules,
        audit: HostAudit,
        cache: PrincipalCache,
    ): HostOperatorService = HostOperatorService(stores, unitOfWork, ids, queries, rules, audit, cache)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostAccess(
        stores: HostStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        roles: HostRoleService,
        modules: ModuleSet,
        rules: UserRules,
        audit: HostAudit,
        properties: IdentityProperties,
    ): HostAccess = HostAccess(stores, unitOfWork, ids, roles, modules.permissions, rules, audit, properties.signIn.lastSeenInterval)

    /**
     * At startup: the first host operators of a new installation (`eolent.identity.bootstrap.host-operators`, only while
     * the deployment has none), then the development host seed (`eolent.identity.host-seed`, refused under a production
     * or prod profile).
     */
    @Bean
    public fun eolentIdentityHostStartup(
        properties: IdentityProperties,
        access: HostAccess,
        environment: Environment,
    ): ApplicationRunner =
        ApplicationRunner {
            // Refused before anything is written: a production host with a seed changes nothing.
            if (properties.hostSeed.isNotEmpty()) {
                check(!environment.acceptsProfiles(Profiles.of("production", "prod"))) {
                    "eolent.identity.host-seed is for development and tests: a production host does not start with it."
                }
            }
            bootstrap(access, properties.bootstrap.configuredOperators())
            properties.hostSeed.forEach { seed ->
                val entry = HostOperatorEntry(seed.issuer, seed.subject ?: seed.id.toString(), seed.displayName)
                // Instances that start together race on the roles the seed makes: the loser repeats and finds them.
                repeat(SEED_ATTEMPTS - 1) {
                    try {
                        return@forEach access.seed(seed.id, entry, seed.administrator, seed.permissions)
                    } catch (_: UniqueViolationException) {
                        // Lost the race: the next attempt reads afresh.
                    }
                }
                access.seed(seed.id, entry, seed.administrator, seed.permissions)
            }
        }

    private fun bootstrap(
        access: HostAccess,
        operators: List<HostOperatorEntry>,
    ) {
        val problems =
            listOfNotNull(
                "eolent.identity.bootstrap.host-operators: every operator needs an issuer and a subject."
                    .takeIf { operators.any { it.issuer.isBlank() || it.subject.isBlank() } },
                "eolent.identity.bootstrap.host-operators: an operator is listed more than once."
                    .takeIf { operators.map { it.issuer.trim() to it.subject.trim() }.toSet().size != operators.size },
            )
        check(problems.isEmpty()) { problems.joinToString(" ") }
        try {
            access.bootstrap(operators)
        } catch (lost: UniqueViolationException) {
            // Another instance created them first; a host with no operator at all could not be administered.
            check(access.anyOperator()) { "eolent.identity.bootstrap.host-operators could not be created: ${lost.message}" }
        }
    }
}
