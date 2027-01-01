package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.identity.application.ExternalCheck
import com.eolentislabs.eolent.identity.application.ExternalGrantRow
import com.eolentislabs.eolent.identity.application.ExternalRoleGrants
import com.eolentislabs.eolent.identity.application.ExternalScope
import com.eolentislabs.eolent.identity.application.FormerIssuer
import com.eolentislabs.eolent.identity.application.GroupMappingCounts
import com.eolentislabs.eolent.identity.application.GroupMappingRecorder
import com.eolentislabs.eolent.identity.application.GroupMappingReports
import com.eolentislabs.eolent.identity.application.GroupSightingStore
import com.eolentislabs.eolent.identity.application.HostOperatorEntry
import com.eolentislabs.eolent.identity.application.HostStores
import com.eolentislabs.eolent.identity.application.IdentityRoleGrants
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.application.PrincipalCache
import com.eolentislabs.eolent.identity.application.PrincipalDirectoryService
import com.eolentislabs.eolent.identity.application.PrincipalLookupService
import com.eolentislabs.eolent.identity.application.RoleAssignments
import com.eolentislabs.eolent.identity.application.RoleQueries
import com.eolentislabs.eolent.identity.application.RoleService
import com.eolentislabs.eolent.identity.application.TenantAdministratorInvitations
import com.eolentislabs.eolent.identity.application.TenantCreatedSubscriber
import com.eolentislabs.eolent.identity.application.UserQueries
import com.eolentislabs.eolent.identity.application.UserRules
import com.eolentislabs.eolent.identity.application.UserService
import com.eolentislabs.eolent.identity.application.isInvitableAddress
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.identity.contracts.PrincipalLookup
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.infrastructure.JdbcExternalSubjects
import com.eolentislabs.eolent.identity.infrastructure.JdbcGroupMappingCounts
import com.eolentislabs.eolent.identity.infrastructure.JdbcGroupRoleStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcGroupSightingStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcPrincipalStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleAssignmentStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleGrantStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcRoleStore
import com.eolentislabs.eolent.identity.infrastructure.JdbcTenantAdministratorReport
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.PersonNames
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorHandover
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorReport
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.InitializingBean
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
import java.time.Duration
import java.time.Instant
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
    DepartmentsController::class,
    IdentityDepartmentsConfiguration::class,
    AccessController::class,
    UsersController::class,
    PeopleController::class,
    TenantAdministratorsController::class,
    IdentityUsersConfiguration::class,
    IdentitySignInConfiguration::class,
    IdentityHostConfiguration::class,
    ExternalGrantsConfiguration::class,
    HostOperatorsController::class,
    HostRolesController::class,
    GroupMappingController::class,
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
            JdbcGroupRoleStore(jdbc, schema.vendor),
        )
    }

    /**
     * The grants of the permission checks: the identity module's, or, with `eolent.identity.external-grants.check-uri`,
     * the company's permission service for ordinary grants and the identity module's for administrators (hub ADR 0016).
     */
    @Bean
    @ConditionalOnMissingBean(RoleGrants::class)
    public fun eolentIdentityRoleGrants(
        stores: IdentityStores,
        host: HostStores,
        properties: IdentityProperties,
        dataSource: DataSource,
        schema: EolentSchema,
        clock: ObjectProvider<Clock>,
        recorder: GroupMappingRecorder,
    ): RoleGrants {
        val identity = IdentityRoleGrants(stores.assignments, host.assignments)
        val external = properties.externalGrants
        if (!external.enabled) return identity
        return ExternalRoleGrants(
            identity,
            HttpExternalGrantSource(checkNotNull(external.checkUri), external.allowedPointer, external.timeout),
            JdbcExternalSubjects(JdbcClient.create(dataSource), schema.vendor),
            external.rows(),
            clock.getIfAvailable { Clock.systemUTC() },
            external.cacheDuration,
            recorder,
        )
    }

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

    /** What the tenants module's host reads say about a tenant's administrator. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantAdministratorReport(
        dataSource: DataSource,
        schema: EolentSchema,
    ): TenantAdministratorReport = JdbcTenantAdministratorReport(JdbcClient.create(dataSource), schema.vendor)

    /** The sightings of the report of the mapping: host-level, no tenant. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentGroupSightingStore(
        dataSource: DataSource,
        schema: EolentSchema,
    ): GroupSightingStore = JdbcGroupSightingStore(JdbcClient.create(dataSource), schema.vendor)

    /** Counts what tokens carried and what the permission service answered, in the background (hub `spec/permissions.md` section 2). */
    @Bean
    @ConditionalOnMissingBean(GroupMappingRecorder::class)
    public fun eolentGroupMappingRecorder(
        store: GroupSightingStore,
        clock: ObjectProvider<Clock>,
    ): GroupMappingRecorderService = GroupMappingRecorderService(store, clock.getIfAvailable { Clock.systemUTC() })

    /** The counts of the report across tenants. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentGroupMappingCounts(
        dataSource: DataSource,
        schema: EolentSchema,
    ): GroupMappingCounts = JdbcGroupMappingCounts(JdbcClient.create(dataSource), schema.vendor)

    /** The report of the mapping, `GET /api/v1/group-mapping`. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentGroupMappingReports(
        sightings: GroupSightingStore,
        counts: GroupMappingCounts,
        properties: IdentityProperties,
        tenants: ObjectProvider<ActiveTenantList>,
        clock: ObjectProvider<Clock>,
    ): GroupMappingReports =
        GroupMappingReports(
            sightings,
            counts,
            properties.signIn.groupRoles.tenantRoles,
            properties.signIn.groupRoles.hostRoles,
            properties.signIn.claims.groups,
            properties.externalGrants.takeIf { it.enabled }?.rows(),
            tenants.ifAvailable,
            clock.getIfAvailable { Clock.systemUTC() },
        )

    @Bean
    public fun eolentIdentityTenantCreated(
        roles: RoleService,
        assignments: RoleAssignments,
        handover: ObjectProvider<TenantAdministratorHandover>,
        unitOfWork: UnitOfWork,
    ): TenantCreatedSubscriber = TenantCreatedSubscriber(roles, assignments, handover.ifAvailable, unitOfWork)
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
        cache: PrincipalCache,
        properties: IdentityProperties,
    ): UserService = UserService(stores, unitOfWork, ids, rules, cache, properties.externalGrants.enabled)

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
    public fun eolentUserQueries(
        stores: IdentityStores,
        properties: IdentityProperties,
        clock: ObjectProvider<Clock>,
    ): UserQueries = UserQueries(stores, properties.signIn.formerIssuer.rule(), clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentPrincipalDirectory(stores: IdentityStores): PrincipalDirectory = PrincipalDirectoryService(stores)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentPrincipalLookup(stores: IdentityStores): PrincipalLookup = PrincipalLookupService(stores)

    // The names of a history (hub spec/history.md): a lookup gives no name that holds "@", so no address gets out.
    @Bean
    @ConditionalOnMissingBean
    public fun eolentPersonNames(
        lookup: PrincipalLookup,
        unitOfWork: UnitOfWork,
    ): PersonNames =
        PersonNames { ids ->
            unitOfWork.run { lookup.getMany(ids) }.mapNotNull { person -> person.displayName?.let { person.id to it } }.toMap()
        }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenantAdministratorInvitations(
        tenants: ObjectProvider<TenantLookup>,
        assignments: RoleAssignments,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
    ): TenantAdministratorInvitations = TenantAdministratorInvitations(tenants.ifAvailable, assignments, unitOfWork, audit.ifAvailable)

    /** Checks the settings against the tenancy mode before anything is written (hub ADR 0017). */
    @Bean
    public fun eolentIdentityTenancyCheck(
        properties: IdentityProperties,
        tenancy: TenancyOptions,
        environment: Environment,
    ): InitializingBean =
        InitializingBean {
            val problems = tenancyProblems(properties, tenancy, environment.acceptsProfiles(Profiles.of("production", "prod")))
            check(problems.isEmpty()) { problems.joinToString(" ") }
        }

    /**
     * At startup: in a `single` deployment the built-in tenant's administrator role, which no `tenants.tenant.created`
     * event brings; then the users of `eolent.identity.seed` (development, tests and samples only); then, in `single`,
     * the first administrators of `eolent.identity.bootstrap.tenant-administrators`.
     */
    @Bean
    public fun eolentIdentitySeed(
        properties: IdentityProperties,
        assignments: RoleAssignments,
        roles: RoleService,
        unitOfWork: UnitOfWork,
        tenancy: TenancyOptions,
    ): ApplicationRunner =
        ApplicationRunner {
            val builtIn = tenancy.builtInTenantId
            if (builtIn != null) {
                TenantContext.inTenant(builtIn) {
                    repeatingLostRaces { unitOfWork.run { roles.ensureAdministratorRole(it) } }
                }
            }
            properties.seed.forEach { seed ->
                // The required values are checked when the settings are bound and by the tenancy check.
                TenantContext.inTenant(checkNotNull(seed.tenantId ?: builtIn)) {
                    // The handler of a new tenant may create the tenant's administrator role at the same moment: the
                    // seed that loses the race on a unique constraint is repeated and finds what the other made.
                    repeatingLostRaces {
                        assignments.seed(
                            checkNotNull(seed.principalId),
                            checkNotNull(seed.email),
                            seed.administrator,
                            seed.permissions,
                            seed.disabled,
                            seed.displayName,
                        )
                    }
                }
            }
            if (builtIn != null) {
                TenantContext.inTenant(builtIn) {
                    properties.bootstrap.configuredAdministrators().forEach { email ->
                        repeatingLostRaces { unitOfWork.run { assignments.inviteFirstAdministrator(email, it) } }
                    }
                }
            }
        }

    // Instances that start together race on unique constraints: the loser repeats and finds what the other made.
    private fun <T> repeatingLostRaces(work: () -> T): T {
        repeat(SEED_ATTEMPTS - 1) {
            try {
                return work()
            } catch (_: UniqueViolationException) {
                // Lost the race: the next attempt reads afresh.
            }
        }
        return work()
    }

    internal companion object {
        fun tenancyProblems(
            properties: IdentityProperties,
            tenancy: TenancyOptions,
            production: Boolean,
        ): List<String> {
            val administrators = properties.bootstrap.configuredAdministrators()
            val builtIn = tenancy.builtInTenantId
            val common =
                "eolent.identity.seed is for development and tests: a production host does not start with it."
                    .takeIf { production && properties.seed.isNotEmpty() }
            return listOfNotNull(common) +
                if (builtIn == null) {
                    multiProblems(properties, administrators)
                } else {
                    singleProblems(properties, administrators, builtIn)
                }
        }

        private fun multiProblems(
            properties: IdentityProperties,
            administrators: List<String>,
        ): List<String> =
            listOfNotNull(
                (
                    "eolent.identity.bootstrap.tenant-administrators belongs to eolent.tenancy.mode=single; " +
                        "in multi use eolent.tenants.seed[].administrator-email."
                ).takeIf { administrators.isNotEmpty() },
                "eolent.identity.seed: every entry needs tenant-id."
                    .takeIf { properties.seed.any { it.tenantId == null } },
            )

        private fun singleProblems(
            properties: IdentityProperties,
            administrators: List<String>,
            builtIn: UUID,
        ): List<String> =
            listOfNotNull(
                "eolent.tenancy.mode=single has no host operators: remove eolent.identity.bootstrap.host-operators."
                    .takeIf { properties.bootstrap.configuredOperators().isNotEmpty() },
                "eolent.tenancy.mode=single has no host operators: remove eolent.identity.host-seed."
                    .takeIf { properties.hostSeed.isNotEmpty() },
                "eolent.tenancy.mode=single has no host operators: remove eolent.identity.sign-in.group-roles.host-roles."
                    .takeIf {
                        properties.signIn.groupRoles.hostRoles
                            .isNotEmpty()
                    },
                "eolent.identity.seed: in a single deployment tenant-id is the built-in tenant's or left out."
                    .takeIf { properties.seed.any { it.tenantId != null && it.tenantId != builtIn } },
                "eolent.identity.bootstrap.tenant-administrators: every entry is an e-mail address."
                    .takeIf { administrators.any { !isInvitableAddress(it) } },
            )
    }
}

private const val DEFAULT_CACHE_SECONDS = 30L
private const val DEFAULT_TIMEOUT_SECONDS = 2L
private const val DEFAULT_TOKEN_LIFETIME_SECONDS = 60L
private const val SEED_ATTEMPTS = 3

/** The settings of the identity module (`eolent.identity`). */
@ConfigurationProperties("eolent.identity")
public data class IdentityProperties(
    /** Users registered at startup with their grants: development, tests and samples only. */
    val seed: List<Seed> = emptyList(),
    /** How a person who signed in at the identity provider becomes a user. */
    val signIn: SignIn = SignIn(),
    /** The first host operators of a new installation. */
    val bootstrap: Bootstrap = Bootstrap(),
    /** Host operators registered at startup with their grants: development, tests and samples only. */
    val hostSeed: List<HostSeed> = emptyList(),
    /** Grants from the company's permission service instead of the identity module's (hub ADR 0016); off by default. */
    val externalGrants: ExternalGrants = ExternalGrants(),
) {
    /**
     * The first host operators of a new installation (`eolent.identity.bootstrap`), created at startup with the host
     * administrator role only while the deployment has no operator, like `createsuperuser`.
     */
    public data class Bootstrap(
        val hostOperators: List<BootstrapOperator> = emptyList(),
        /** The addresses invited as the first administrators of the built-in tenant (`single` only). */
        val tenantAdministrators: List<String> = emptyList(),
    ) {
        /** The addresses really configured: empty entries, as unset environment variables leave them, are left out. */
        public fun configuredAdministrators(): List<String> = tenantAdministrators.filter { it.isNotBlank() }

        /**
         * The operators really configured: an entry that is empty throughout is left out, as configuration from
         * environment variables that always names the entry, empty until it is set up, means none.
         */
        public fun configuredOperators(): List<HostOperatorEntry> =
            hostOperators
                .filter { !it.issuer.isNullOrBlank() || !it.subject.isNullOrBlank() || !it.displayName.isNullOrBlank() }
                .map { HostOperatorEntry(it.issuer.orEmpty(), it.subject.orEmpty(), it.displayName) }
    }

    /** An operator of the bootstrap: the issuer and subject the identity provider sends for the person. */
    public data class BootstrapOperator(
        val issuer: String? = null,
        val subject: String? = null,
        val displayName: String? = null,
    )

    /**
     * A seeded host operator with the id [principalId] (the `sub` of its own tokens): the host administrator, or holding
     * [permissions], which may name tenant permissions for a host that lets host principals hold them.
     */
    public data class HostSeed(
        /** Required: the operator's id, the `sub` of the tokens the host accepts for it. */
        val principalId: UUID? = null,
        val issuer: String = OwnTokenIssuer.ISSUER,
        /** The principal id when it is not given. */
        val subject: String? = null,
        val displayName: String? = null,
        val administrator: Boolean = false,
        val permissions: List<String> = emptyList(),
    ) {
        init {
            // A missing value is named here: the binding reports it with the entry's index.
            requireNotNull(principalId) { "eolent.identity.host-seed: every entry needs principal-id (the sub of the operator's tokens)." }
        }

        /** [principalId], present by the check above, which runs when the settings are bound. */
        val id: UUID get() = checkNotNull(principalId)
    }

    /** The settings of sign-in (`eolent.identity.sign-in`). */
    public data class SignIn(
        /**
         * Issuers of tokens whose `sub` is the Eolent principal id already (the tokens a test, a sample or a conformance
         * run signs with [com.eolentislabs.eolent.web.platform.OwnTokenIssuer]). A production host refuses to start with one.
         */
        val principalIdIssuers: List<String> = emptyList(),
        /** Whether a person who signs in with no invitation gets a user with no role (off: only invited people sign in). */
        val autoProvision: Boolean = false,
        /** The most users auto-provisioning creates per tenant per minute, counted by each instance. */
        val autoProvisionLimitPerMinute: Int = 60,
        /**
         * How long an instance remembers which user a token belongs to (0 to 60 seconds): another instance refuses a
         * disabled user within this time.
         */
        val principalCacheDuration: Duration = Duration.ofSeconds(DEFAULT_CACHE_SECONDS),
        /** How rarely the time of a user's last sign-in is written. */
        val lastSeenInterval: Duration = Duration.ofHours(1),
        /** The names of the claims of the identity provider's tokens. */
        val claims: ClaimNames = ClaimNames(),
        /** Assignments from groups; off by default. */
        val groupRoles: GroupRoleMapping = GroupRoleMapping(),
        /** The rule for a change of identity provider (hub ADR 0037); off while unset. */
        val formerIssuer: FormerIssuerSettings = FormerIssuerSettings(),
    )

    /**
     * A deployment that changes its identity provider moves the people of the former issuer at their first sign-in
     * (`eolent.identity.sign-in.former-issuer`, hub `spec/tokens.md` section 5b): [issuer] is the exact `iss` they are bound
     * to now, [until] a UTC time at most 90 days ahead, and [administrators] the addresses of the tenant administrators who
     * may move. Set by configuration only, never through the API.
     */
    public data class FormerIssuerSettings(
        val issuer: String? = null,
        val until: Instant? = null,
        val administrators: List<String> = emptyList(),
    ) {
        /** The issuer really set: empty, as an unset environment variable leaves it, is none. */
        public fun configuredIssuer(): String? = issuer?.takeIf { it.isNotBlank() }

        /** The addresses really listed, trimmed and in lower case, as an invitation compares them. */
        public fun configuredAdministrators(): Set<String> =
            administrators.filter { it.isNotBlank() }.map(Principal::normalizeEmail).toSet()

        /** The rule for the sign-in; null while either of issuer and end date is not set. */
        public fun rule(): FormerIssuer? =
            configuredIssuer()?.let { issuer -> until?.let { FormerIssuer(issuer, it, configuredAdministrators()) } }
    }

    /** The names of the claims of an identity provider's token; the standard ones and `tenant_id` by default. */
    public data class ClaimNames(
        val issuer: String = "iss",
        /** The provider's own id of the person. */
        val subject: String = "sub",
        /** The tenant the person belongs to, a UUID; the provider sets it. */
        val tenant: String = "tenant_id",
        val email: String = "email",
        /** Whether the provider verified the address (`true`). */
        val emailVerified: String = "email_verified",
        val name: String = "name",
        /** The groups the person is in at the issuer, an array of strings (hub `spec/tokens.md`). */
        val groups: String = "groups",
    )

    /**
     * Assignments from groups (hub `spec/permissions.md` section 2): which tenant role each group of a token calls for,
     * `@administrator` for the tenant's administrator role. Off while [tenantRoles] is empty.
     */
    public data class GroupRoleMapping(
        val tenantRoles: Map<String, String> = emptyMap(),
        /** Which host role each group of a host operator's token calls for, `@administrator` for the host administrator role. */
        val hostRoles: Map<String, String> = emptyMap(),
        /** The longest a token that carries groups may live; 60 seconds at most (hub `spec/tokens.md` section 4). */
        val maxTokenLifetime: Duration = Duration.ofSeconds(DEFAULT_TOKEN_LIFETIME_SECONDS),
    )

    /**
     * Grants from an external source: one `GET` of [checkUri] per [mapping] row and principal (placeholders `{issuer}`,
     * `{subject}`, `{tenant}`, `{resource}`, `{verb}`), the answer a boolean at [allowedPointer]. On when [checkUri] is set.
     */
    public data class ExternalGrants(
        val checkUri: String? = null,
        val allowedPointer: String = "/allowed",
        val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
        /** How long the answer for a principal is kept: 0 to 60 seconds. */
        val cacheDuration: Duration = Duration.ofSeconds(DEFAULT_CACHE_SECONDS),
        val mapping: List<ExternalGrantMapping> = emptyList(),
    ) {
        /** Whether grants come from the external source. */
        val enabled: Boolean get() = !checkUri.isNullOrBlank()

        internal fun rows(): List<ExternalGrantRow> =
            mapping.map { row ->
                ExternalGrantRow(
                    ExternalCheck(row.resource.orEmpty(), row.verb.orEmpty()),
                    row.grants,
                    if (row.scope.equals("host", ignoreCase = true)) ExternalScope.HOST else ExternalScope.TENANT,
                )
            }
    }

    /** One row of the external grants: passing [verb] on [resource] grants [grants] (`tenant` or `host` [scope]). */
    public data class ExternalGrantMapping(
        val resource: String? = null,
        val verb: String? = null,
        val grants: List<String> = emptyList(),
        val scope: String = "tenant",
    )

    /**
     * A seeded user: an active user (a disabled one when [disabled]) of [tenantId] with the id [principalId], an administrator or
     * holding [permissions].
     */
    public data class Seed(
        /** The tenant of the user; required in `multi`, the built-in tenant when left out in `single`. */
        val tenantId: UUID? = null,
        /** Required: the user's id, the `sub` of the tokens the host accepts for it. */
        val principalId: UUID? = null,
        /** Required: the user's address. */
        val email: String? = null,
        val administrator: Boolean = false,
        val permissions: List<String> = emptyList(),
        /** Created disabled (for the conformance suite's disabled caller); not with [administrator]. An existing user keeps its status. */
        val disabled: Boolean = false,
        /** The user's display name, given when the seed creates the user. */
        val displayName: String? = null,
    ) {
        init {
            // A missing value is named here: the binding reports it with the entry's index.
            val missing =
                listOfNotNull(
                    "principal-id".takeIf { principalId == null },
                    "email".takeIf { email.isNullOrBlank() },
                )
            require(missing.isEmpty()) {
                "eolent.identity.seed: every entry needs principal-id and email; missing: ${missing.joinToString()}."
            }
            require(!(disabled && administrator)) { "eolent.identity.seed: a disabled user cannot be an administrator." }
        }
    }
}
