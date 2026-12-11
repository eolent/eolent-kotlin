package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.AutoProvisionLimiter
import com.eolentislabs.eolent.identity.application.GroupMappingRecorder
import com.eolentislabs.eolent.identity.application.GroupRoleSettings
import com.eolentislabs.eolent.identity.application.GroupRoles
import com.eolentislabs.eolent.identity.application.HostAccess
import com.eolentislabs.eolent.identity.application.HostAudit
import com.eolentislabs.eolent.identity.application.HostGroupRoles
import com.eolentislabs.eolent.identity.application.HostStores
import com.eolentislabs.eolent.identity.application.IdentityStores
import com.eolentislabs.eolent.identity.application.PrincipalCache
import com.eolentislabs.eolent.identity.application.SignInResolver
import com.eolentislabs.eolent.identity.application.SignInSettings
import com.eolentislabs.eolent.identity.application.UserRules
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.tenants.contracts.TenantSummary
import com.eolentislabs.eolent.web.security.TokenClaimsMapping
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Sign-in: the identity provider's person becomes a user of a tenant ([IdentitySignIn]), unless the host declares its own
 * [TokenClaimsMapping] (an application that signs its users in itself uses [TokenClaimsMapping.UNCHANGED]).
 */
@Configuration(proxyBeanMethods = false)
public class IdentitySignInConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentPrincipalCache(
        properties: IdentityProperties,
        clock: ObjectProvider<Clock>,
    ): PrincipalCache = PrincipalCache(properties.signIn.principalCacheDuration, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSignInResolver(
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        ids: IdGenerator,
        rules: UserRules,
        properties: IdentityProperties,
        clock: ObjectProvider<Clock>,
    ): SignInResolver {
        val signIn = properties.signIn
        return SignInResolver(
            stores,
            unitOfWork,
            ids,
            rules,
            SignInSettings(signIn.autoProvision, signIn.autoProvisionLimitPerMinute, signIn.lastSeenInterval),
            AutoProvisionLimiter(signIn.autoProvisionLimitPerMinute, clock.getIfAvailable { Clock.systemUTC() }),
        )
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentGroupRoles(
        stores: IdentityStores,
        unitOfWork: UnitOfWork,
        rules: UserRules,
        properties: IdentityProperties,
        clock: ObjectProvider<Clock>,
    ): GroupRoles {
        val mapping = properties.signIn.groupRoles
        return GroupRoles(
            stores,
            unitOfWork,
            rules,
            GroupRoleSettings(mapping.tenantRoles),
            clock.getIfAvailable { Clock.systemUTC() },
            properties.signIn.principalCacheDuration,
        )
    }

    @Bean
    @ConditionalOnMissingBean(TokenClaimsMapping::class)
    public fun eolentIdentitySignIn(
        resolver: SignInResolver,
        cache: PrincipalCache,
        tenants: ObjectProvider<TenantLookup>,
        directory: ObjectProvider<TenantDirectory>,
        tenancy: TenancyOptions,
        properties: IdentityProperties,
        host: HostAccess,
        groupRoles: GroupRoles,
        hostGroupRoles: HostGroupRoles,
        recorder: GroupMappingRecorder,
    ): IdentitySignIn =
        IdentitySignIn(
            resolver,
            cache,
            // Without the tenants module, a host's own directory says which tenants exist.
            tenants.ifAvailable ?: directory.ifAvailable?.let(::DirectoryTenants),
            properties.signIn,
            host,
            tenancy,
            groupRoles,
            hostGroupRoles,
            recorder,
        )

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHostGroupRoles(
        stores: HostStores,
        unitOfWork: UnitOfWork,
        rules: UserRules,
        audit: HostAudit,
        properties: IdentityProperties,
        clock: ObjectProvider<Clock>,
    ): HostGroupRoles =
        HostGroupRoles(
            stores,
            unitOfWork,
            rules,
            audit,
            properties.signIn.groupRoles.hostRoles,
            clock.getIfAvailable { Clock.systemUTC() },
            properties.signIn.principalCacheDuration,
        )

    /**
     * Checks the settings of sign-in at startup, also for a host that brings its own [TokenClaimsMapping]: a host with
     * wrong ones, or with principal-id issuers under a production profile, does not start.
     */
    @Bean
    public fun eolentIdentitySignInCheck(
        properties: IdentityProperties,
        environment: Environment,
    ): InitializingBean =
        InitializingBean {
            val problems = problems(properties.signIn, environment.acceptsProfiles(Profiles.of("production", "prod")))
            check(problems.isEmpty()) { problems.joinToString(" ") }
        }

    internal companion object {
        private val MAX_CACHE: Duration = Duration.ofSeconds(60)

        fun problems(
            signIn: IdentityProperties.SignIn,
            production: Boolean,
        ): List<String> =
            listOfNotNull(
                "eolent.identity.sign-in.principal-id-issuers is for tests, samples and conformance runs: a production host does not start with it."
                    .takeIf { production && signIn.principalIdIssuers.isNotEmpty() },
                "eolent.identity.sign-in.principal-id-issuers: an issuer is not empty."
                    .takeIf { signIn.principalIdIssuers.any { it.isBlank() } },
                "eolent.identity.sign-in.auto-provision-limit-per-minute is at least 1."
                    .takeIf { signIn.autoProvisionLimitPerMinute < 1 },
                "eolent.identity.sign-in.principal-cache-duration is between 0 and 60 seconds: a disabled user is refused within 60 seconds."
                    .takeIf { signIn.principalCacheDuration.isNegative || signIn.principalCacheDuration > MAX_CACHE },
                "eolent.identity.sign-in.last-seen-interval is not negative."
                    .takeIf { signIn.lastSeenInterval.isNegative },
                "eolent.identity.sign-in.group-roles.max-token-lifetime is between 1 and 60 seconds (hub spec/tokens.md section 4)."
                    .takeIf { signIn.groupRoles.maxTokenLifetime.seconds !in 1..MAX_CACHE.seconds },
                "eolent.identity.sign-in.group-roles.tenant-roles: a group and a role name are not empty."
                    .takeIf { signIn.groupRoles.tenantRoles.any { (group, role) -> group.isBlank() || role.isBlank() } },
                "eolent.identity.sign-in.group-roles.host-roles: a group and a role name are not empty."
                    .takeIf { signIn.groupRoles.hostRoles.any { (group, role) -> group.isBlank() || role.isBlank() } },
            )
    }
}

private class DirectoryTenants(
    private val directory: TenantDirectory,
) : TenantLookup {
    override fun get(id: UUID): TenantSummary? =
        directory.findById(id)?.let { TenantSummary(it.id, it.slug, it.name ?: it.slug, it.status == TenantStatus.SUSPENDED) }

    override fun getMany(ids: Collection<UUID>): List<TenantSummary> = ids.mapNotNull(::get)
}
