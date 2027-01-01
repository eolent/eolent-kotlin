package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.BoundCreatePermissions
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.AuditOptions
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.DeniedAuditLimiter
import com.eolentislabs.eolent.kernel.audit.DeniedAuditRecorder
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.audit.TenantSwitchAuditor
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.events.EventOptions
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.manifest.ManifestEvent
import com.eolentislabs.eolent.kernel.manifest.ManifestRecordAccess
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.BuiltInTenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.web.EolentKernelAutoConfiguration
import com.eolentislabs.eolent.web.EolentProperties
import com.eolentislabs.eolent.web.EolentWebAutoConfiguration
import com.eolentislabs.eolent.web.ProblemWriter
import com.eolentislabs.eolent.web.RequestTrace
import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Lazy
import org.springframework.core.Ordered
import org.springframework.core.convert.converter.Converter
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtClaimNames
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.web.ErrorResponse
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.util.ServletRequestPathUtils
import java.time.Clock
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

/**
 * Authentication, tenant resolution and the checks of each operation, with their audit hooks. The ports the modules
 * provide (the tenant directory, role grants, tenant features) fall back to empty ones, so an application without them
 * resolves no tenant and grants nothing.
 */
@AutoConfiguration(after = [EolentKernelAutoConfiguration::class, EolentWebAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(EolentProperties::class)
public class EolentSecurityAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentBearerAuthenticator(
        properties: EolentProperties,
        mapping: ObjectProvider<TokenClaimsMapping>,
        tenancy: TenancyOptions,
    ): BearerAuthenticator =
        jwtDecoder(properties.jwt)?.let {
            JwtBearerAuthenticator(it, tenancy, mapping.getIfAvailable { TokenClaimsMapping.UNCHANGED })
        } ?: BearerAuthenticator.NONE

    @Bean
    @ConditionalOnMissingBean
    public fun eolentTenancyOptions(properties: EolentProperties): TenancyOptions {
        val tenancy = properties.tenancy
        return TenancyOptions(
            tenancy.baseDomain,
            tenancy.reservedLabels,
            tenancy.mode,
            tenancy.builtInTenantId,
            tenancy.builtInTenantName,
        )
    }

    /** The start-up checks of a `single` deployment that need more than the tenancy settings. */
    @Bean
    public fun eolentSingleTenancyCheck(
        tenancy: TenancyOptions,
        modules: ModuleSet,
        properties: EolentProperties,
    ): SingleTenancyCheck {
        // Checked when the bean is made, before any application runner or request.
        if (tenancy.isSingle) {
            check(modules.manifests.none { it.name == TENANTS_MODULE }) {
                "eolent.tenancy.mode=single has no tenants module: remove eolent-tenants, or set the mode to multi."
            }
            check(!properties.access.hostPrincipalsMayHoldTenantPermissions) {
                "eolent.tenancy.mode=single has no host principals: " +
                    "remove eolent.access.host-principals-may-hold-tenant-permissions."
            }
        }
        return SingleTenancyCheck()
    }

    /** A `single` deployment knows its one tenant without the tenants module. */
    @Bean
    @ConditionalOnMissingBean(TenantDirectory::class)
    @ConditionalOnProperty(prefix = "eolent.tenancy", name = ["mode"], havingValue = "single")
    public fun eolentBuiltInTenantDirectory(tenancy: TenancyOptions): BuiltInTenantDirectory = BuiltInTenantDirectory(tenancy)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentOperationRegistry(modules: ModuleSet): OperationRegistry = OperationRegistry(modules)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentAccessEvaluator(
        modules: ModuleSet,
        grants: ObjectProvider<RoleGrants>,
        properties: EolentProperties,
        boundTenants: ObjectProvider<BoundTenantProvider>,
    ): AccessEvaluator =
        AccessEvaluator(
            modules.permissions,
            grants.getIfAvailable { NO_GRANTS },
            properties.access.hostPrincipalsMayHoldTenantPermissions,
            // Without a provider (no data layer) no tenant is the bound one, so such a create is refused everywhere.
            BoundCreatePermissions(modules) { boundTenants.ifAvailable?.boundTenant(it) },
        )

    /** The handlers marked with [EolentOperation] are checked against the manifests at startup. */
    @Bean
    public fun eolentOperationCheck(
        registry: OperationRegistry,
        @Qualifier("requestMappingHandlerMapping") mapping: RequestMappingHandlerMapping,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            val problems = registry.problems(mapping.handlerMethods)
            check(problems.isEmpty()) { "The operations do not match the manifests:\n" + problems.joinToString("\n") { "  - $it" } }
        }

    @Bean
    public fun eolentRequestFilter(
        registry: OperationRegistry,
        @Qualifier("requestMappingHandlerMapping") mapping: RequestMappingHandlerMapping,
        authenticator: BearerAuthenticator,
        directory: ObjectProvider<TenantDirectory>,
        tenancy: TenancyOptions,
        modules: ModuleSet,
        access: AccessEvaluator,
        tenantFeatures: ObjectProvider<TenantFeatures>,
        audit: ObjectProvider<SecurityAudit>,
        departments: ObjectProvider<DepartmentMembership>,
        writer: ProblemWriter,
    ): FilterRegistrationBean<EolentRequestFilter> {
        val checks =
            RequestChecks(
                operations = { request -> operationOf(request, mapping, registry) },
                authenticator = authenticator,
                directory = directory.getIfAvailable { NO_TENANTS },
                tenancy = tenancy,
                permissions = modules.permissions,
                access = access,
                features = modules.features,
                tenantFeatures = tenantFeatures.getIfAvailable { TenantFeatures.NONE },
                audit = audit.getIfAvailable { SecurityAudit() },
                recordScopes =
                    modules.manifests
                        .flatMap { it.entities }
                        .mapNotNull { it.recordAccess }
                        .takeIf { it.isNotEmpty() }
                        ?.let { rules ->
                            RecordScopeResolver(
                                access,
                                departments.getIfAvailable { DepartmentMembership.NONE },
                                rules.any { it.rule == ManifestRecordAccess.Rule.DEPARTMENT },
                            )
                        },
            )
        // Right after the request trace, so every answer of the checks carries the request's trace.
        return FilterRegistrationBean(EolentRequestFilter(checks, writer)).apply { order = Ordered.HIGHEST_PRECEDENCE + 1 }
    }

    /**
     * Builds the envelopes of the events the modules publish, with the request's trace (hub `spec/events.md`). Lazy: it
     * checks the events' schemas when it is created, which only an application that publishes events (it has an outbox)
     * needs to pass. The data layer's unit of work resolves it at startup on purpose, so such an application fails then.
     */
    @Bean
    @Lazy
    @ConditionalOnMissingBean
    public fun eolentEventEnvelopeFactory(
        modules: ModuleSet,
        ids: IdGenerator,
        clock: Clock,
        properties: EolentProperties,
    ): EventEnvelopeFactory =
        EventEnvelopeFactory(modules, ids, clock, EventOptions(properties.events.schemaBaseUri), trace = RequestTrace.SOURCE)

    /**
     * Records the changes of audited entities in the outbox of a unit of work (hub `spec/audit.md` section 1.1). Lazy, like
     * the event factory it needs; it records nothing while the audit module is not installed.
     */
    @Bean
    @Lazy
    @ConditionalOnMissingBean
    public fun eolentAuditTrail(
        modules: ModuleSet,
        events: EventEnvelopeFactory,
        ids: IdGenerator,
        clock: Clock,
        options: ObjectProvider<AuditOptions>,
    ): AuditTrail = AuditTrail(modules, AuditEntryFactory(events, ids, clock, options.getIfAvailable { AuditOptions() }))

    /**
     * The audit hooks, when the application has an outbox to write to and the audit module, which declares the audit
     * events, is installed; otherwise none. The outbox is looked up when this bean is created, not by a condition, so an
     * outbox from a module that is configured later (the data layer) is found too.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSecurityAudit(
        modules: ModuleSet,
        outbox: ObjectProvider<OutboxWriter>,
        events: ObjectProvider<EventEnvelopeFactory>,
        limiter: DeniedAuditLimiter,
        directory: ObjectProvider<TenantDirectory>,
        ids: IdGenerator,
        clock: Clock,
    ): SecurityAudit {
        val writer = outbox.ifAvailable ?: return SecurityAudit()
        val published =
            modules.manifests.flatMap { m ->
                m.events.filter { it.direction == ManifestEvent.Direction.PUBLISHES }.map { it.name }
            }
        if (AuditEntryFactory.ENTRY_EVENT !in published || AuditEntryFactory.HOST_ENTRY_EVENT !in published) return SecurityAudit()
        val factory = AuditEntryFactory(events.getObject(), ids, clock)
        return SecurityAudit(
            DeniedAuditRecorder(modules, factory, limiter, writer, clock),
            TenantSwitchAuditor(factory, writer, limiter, directory.getIfAvailable { NO_TENANTS }, clock),
        )
    }

    /** Present once the start-up checks of the tenancy mode have passed. */
    public class SingleTenancyCheck internal constructor()

    internal companion object {
        const val MIN_SECRET_BYTES = 32
        const val TENANTS_MODULE = "tenants"

        val NO_TENANTS: TenantDirectory =
            object : TenantDirectory {
                override fun findById(id: UUID): TenantInfo? = null

                override fun findBySlug(slug: String): TenantInfo? = null
            }

        val NO_GRANTS: RoleGrants =
            object : RoleGrants {
                override fun tenantGrants(
                    tenantId: UUID,
                    principalId: UUID,
                ): Set<PermissionName> = emptySet()

                override fun isTenantAdministrator(
                    tenantId: UUID,
                    userId: UUID,
                ): Boolean = false

                override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

                override fun isHostAdministrator(principalId: UUID): Boolean = false
            }

        // The operation of the handler that will answer the request, or null for a route that has none (Spring MVC answers
        // those: 404, 405 and the like).
        @Suppress("TooGenericExceptionCaught")
        fun operationOf(
            request: HttpServletRequest,
            mapping: RequestMappingHandlerMapping,
            registry: OperationRegistry,
        ): OperationRequirements? {
            val parsed = ServletRequestPathUtils.hasParsedRequestPath(request)
            return try {
                if (!parsed) ServletRequestPathUtils.parseAndCache(request)
                (mapping.getHandler(request)?.handler as? HandlerMethod)?.let(registry::requirementsOf)
            } catch (exception: Exception) {
                // A routing error (405, 415 and the like) has no operation, and Spring MVC answers it; any other failure
                // fails closed, so a route is never served unchecked because its lookup broke.
                if (exception is ErrorResponse) null else throw exception
            } finally {
                if (!parsed) ServletRequestPathUtils.clearParsedRequestPath(request)
            }
        }

        fun jwtDecoder(configured: EolentProperties.Jwt): JwtDecoder? {
            // The audience fails closed: named but empty next to an identity provider would silently accept tokens issued
            // for any of the provider's applications, so it stops the start instead.
            require(
                configured.audience == null || configured.audience.isNotBlank() ||
                    (configured.issuerUri.isNullOrBlank() && configured.jwkSetUri.isNullOrBlank()),
            ) {
                "eolent.jwt.audience is empty: set it to the id of this API at the identity provider (or remove the setting)."
            }
            // Any other empty value counts as unset: `EOLENT_JWT_ISSUER_URI=` in an environment file must not fail with
            // "URI is not absolute".
            val jwt =
                configured.copy(
                    issuerUri = configured.issuerUri?.ifBlank { null },
                    jwkSetUri = configured.jwkSetUri?.ifBlank { null },
                    secret = configured.secret?.ifBlank { null },
                    audience = configured.audience?.ifBlank { null },
                )
            require(jwt.secret == null || (jwt.jwkSetUri == null && jwt.issuerUri == null)) {
                "eolent.jwt: set the identity provider's keys (jwk-set-uri or issuer-uri) or a secret, not both."
            }
            val decoder =
                when {
                    jwt.jwkSetUri != null -> NimbusJwtDecoder.withJwkSetUri(jwt.jwkSetUri).build()
                    jwt.issuerUri != null -> NimbusJwtDecoder.withIssuerLocation(jwt.issuerUri).build()
                    jwt.secret != null -> secretDecoder(jwt.secret)
                    else -> return null
                }
            val validators =
                listOfNotNull(
                    if (jwt.issuerUri != null) JwtValidators.createDefaultWithIssuer(jwt.issuerUri) else JwtValidators.createDefault(),
                    jwt.audience?.let(::audienceValidator),
                )
            decoder.setJwtValidator(DelegatingOAuth2TokenValidator(validators))
            decoder.setClaimSetConverter(withoutMadeUpIssueTime())
            return decoder
        }

        // Spring writes an `iat` of one second before `exp` into a token that has none. The token contract needs to know
        // whether a token has one (hub spec/tokens.md: a token with groups and no iat is refused), so the made-up one goes.
        fun withoutMadeUpIssueTime(): Converter<Map<String, Any>, Map<String, Any>> {
            val defaults = MappedJwtClaimSetConverter.withDefaults(emptyMap())
            return Converter { raw ->
                val mapped = defaults.convert(raw).orEmpty()
                if (JwtClaimNames.IAT in raw) mapped else mapped - JwtClaimNames.IAT
            }
        }

        // A token without `aud`, or with another audience, is refused like any invalid token.
        fun audienceValidator(audience: String): OAuth2TokenValidator<Jwt> =
            OAuth2TokenValidator { token ->
                if (audience in token.audience.orEmpty()) {
                    OAuth2TokenValidatorResult.success()
                } else {
                    OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "The token is not for this audience.", null))
                }
            }

        fun secretDecoder(secret: String): NimbusJwtDecoder {
            val key = secret.toByteArray()
            require(key.size >= MIN_SECRET_BYTES) { "eolent.jwt.secret must have at least $MIN_SECRET_BYTES bytes for HS256." }
            return NimbusJwtDecoder.withSecretKey(SecretKeySpec(key, "HmacSHA256")).macAlgorithm(MacAlgorithm.HS256).build()
        }
    }
}
