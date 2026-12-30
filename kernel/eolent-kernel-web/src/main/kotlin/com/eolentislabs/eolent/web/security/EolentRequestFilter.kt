package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.FeatureCatalog
import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.FeatureValue
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.audit.AuditOperation
import com.eolentislabs.eolent.kernel.audit.DeniedAttempt
import com.eolentislabs.eolent.kernel.audit.DeniedAuditRecorder
import com.eolentislabs.eolent.kernel.audit.NamedTenant
import com.eolentislabs.eolent.kernel.audit.TenantSwitchAuditor
import com.eolentislabs.eolent.kernel.errors.Confirmations
import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantError
import com.eolentislabs.eolent.kernel.tenancy.TenantResolution
import com.eolentislabs.eolent.kernel.tenancy.TenantResolver
import com.eolentislabs.eolent.kernel.tenancy.TenantSignals
import com.eolentislabs.eolent.web.Problem
import com.eolentislabs.eolent.web.ProblemWriter
import com.eolentislabs.eolent.web.RequestTrace
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

// The scope of an operation: its name for the audit log, and what its caller confirms (hub spec/warnings.md). Only a
// caller confirms; a public operation, such as a webhook, never does.
private fun inOperation(
    request: HttpServletRequest,
    operation: OperationRequirements?,
    caller: Caller?,
    block: () -> Unit,
) {
    if (operation == null) return block()
    AuditOperation.run(operation.operationId) {
        if (caller == null) return@run block()
        Confirmations.run(Confirmations.parse(request.getHeaders(Confirmations.HEADER)?.toList().orEmpty()), block)
    }
}

/** The values a tenant sets for features; the settings and features module provides them. */
public fun interface TenantFeatures {
    /** The tenant's own values, which override the manifest defaults. */
    public fun overrides(tenantId: UUID): Map<FeatureName, FeatureValue>

    public companion object {
        public val NONE: TenantFeatures = TenantFeatures { emptyMap() }
    }
}

/** The audit hooks of the request checks; each is absent when the application has no audit stack. */
public class SecurityAudit(
    public val denied: DeniedAuditRecorder? = null,
    public val tenantSwitches: TenantSwitchAuditor? = null,
)

/**
 * The [RecordScope] of a request (hub `spec/record-access.md`): the person, their departments (asked only when an entity
 * has the department rule) and the tenant permissions they hold, which each owned entity reads for its own `readAll`
 * and `writeAll`. An agent is the user it acts for.
 */
public class RecordScopeResolver(
    private val access: AccessEvaluator,
    private val departments: DepartmentMembership,
    private val needsDepartments: Boolean,
) {
    public fun resolve(
        caller: Caller,
        tenantId: UUID,
    ): RecordScope {
        val person = caller.onBehalfOf ?: caller.id
        val held = access.effectivePermissions(caller, tenantId).mapTo(HashSet()) { it.value }
        return RecordScope(person, if (needsDepartments) departments.departmentsOf(person) else emptySet(), held)
    }
}

/** What the filter uses, together. */
public class RequestChecks(
    public val operations: (HttpServletRequest) -> OperationRequirements?,
    public val authenticator: BearerAuthenticator,
    public val directory: TenantDirectory,
    public val tenancy: TenancyOptions,
    public val permissions: PermissionCatalog,
    public val access: AccessEvaluator,
    public val features: FeatureCatalog,
    public val tenantFeatures: TenantFeatures,
    public val audit: SecurityAudit,
    /** Binds the record scope of an application that has an entity with `recordAccess`; null otherwise. */
    public val recordScopes: RecordScopeResolver? = null,
)

/**
 * The checks of every request, in the order of hub `spec/permissions.md` section 1: authentication (`401`), tenant
 * resolution (hub `spec/tenancy.md`), then, for the operation, its permission (`403 Eolent.Forbidden`) and its feature
 * (`403 Eolent.FeatureDisabled`). The caller and the tenant are bound in
 * [com.eolentislabs.eolent.kernel.tenancy.TenantContext] for the rest of the request; refusals and tenant switches are
 * audited when the application has an audit stack.
 */
public class EolentRequestFilter(
    private val checks: RequestChecks,
    private val writer: ProblemWriter,
) : OncePerRequestFilter() {
    private val log: System.Logger = System.getLogger(EolentRequestFilter::class.java.name)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val operation = checks.operations(request)
        operation?.let { request.setAttribute(OPERATION, it) }
        val authentication =
            try {
                authenticate(request)
            } catch (refused: EolentException) {
                // A mapping of tokens that names its own answer (a sign-in over a rate limit) gets it where the operation
                // needs a caller; a public operation answers as it would without a token.
                if (operation?.needsCaller == true) return writer.write(request, response, Problem.of(refused))
                Authentication.Invalid
            }
        // A single deployment knows only users and agents of its built-in tenant, whatever authenticator made the caller.
        val builtIn = checks.tenancy.builtInTenantId
        val caller = (authentication as? Authentication.Valid)?.caller?.takeIf { builtIn == null || it.tenantId == builtIn }
        // An invalid token counts as no caller, as in other bearer schemes: it is refused where the operation needs a caller,
        // and a public operation answers as it would without it.
        if (caller == null && operation?.needsCaller == true) {
            return writer.write(request, response, Problem(PlatformErrors.UNAUTHENTICATED))
        }
        // Host-only operations are not offered in a single deployment: nobody there could pass them, and 404 tells a
        // tenant principal nothing about them.
        if (checks.tenancy.isSingle && operation?.hostOnly == true) {
            return writer.write(request, response, Problem(PlatformErrors.NOT_FOUND))
        }
        val tenancy = operation?.tenancy ?: Tenancy.NONE
        val resolution = resolve(request, caller, tenancy)
        val error = resolution.error
        if (error != null) return refuse(request, response, error, caller, operation)
        // A none operation does not use a tenant, even a resolved one (spec/tenancy.md section 3).
        val tenantId = resolution.tenant?.id?.takeIf { tenancy == Tenancy.TENANT_SCOPED }
        if (!acceptedSwitch(caller, tenantId, operation)) return writer.write(request, response, Problem(PlatformErrors.UNAVAILABLE))
        TenantContext.run(tenantId, caller) {
            val run = { proceed(request, response, chain, operation, caller, tenantId) }
            inOperation(request, operation, caller, run)
        }
    }

    private fun refuse(
        request: HttpServletRequest,
        response: HttpServletResponse,
        error: TenantError,
        caller: Caller?,
        operation: OperationRequirements?,
    ) {
        writer.write(request, response, problemOf(error))
        if (error == TenantError.FORBIDDEN && caller != null && caller.isHost) refusedSwitch(request, caller, operation)
    }

    private fun proceed(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
        operation: OperationRequirements?,
        caller: Caller?,
        tenantId: UUID?,
    ) {
        if (operation != null && caller != null) {
            try {
                demand(operation, caller, tenantId)
            } catch (refusal: EolentException) {
                writer.write(request, response, Problem.of(refusal))
                // A source of grants that could not answer (503) is an outage, not a denied attempt.
                if (refusal.type.code == PlatformErrors.UNAVAILABLE.code) return
                // Best effort (spec/audit.md section 1): recorded off the request's thread, so a refusal is answered at
                // once, also in a burst, and the recorder's write never delays or changes it.
                val attempt = DeniedAttempt(caller, tenantId, operation.operationId, request.method, request.requestURI)
                RequestTrace.inBackground(request) { record(attempt) }
                return
            }
        }
        val resolver = checks.recordScopes
        if (resolver != null && caller != null && tenantId != null) {
            RecordScopes.run(resolver.resolve(caller, tenantId)) { chain.doFilter(request, response) }
        } else {
            chain.doFilter(request, response)
        }
    }

    // The permission first, so that a caller without it gets the same answer whatever the feature's state.
    private fun demand(
        operation: OperationRequirements,
        caller: Caller,
        tenantId: UUID?,
    ) {
        // A user or agent holds permissions in its own tenant; a host principal holds host permissions, and, where the
        // deployment allows it, the tenant permissions of its host-level roles while it acts within the resolved tenant.
        val of = if (caller.isHost) tenantId else caller.tenantId
        operation.permission?.let { checks.access.demand(caller, of, it) }
        operation.alsoRequires.forEach { checks.access.demand(caller, of, it) }
        operation.feature?.let { feature ->
            val tenant = checkNotNull(tenantId) { "The feature gate $feature belongs on tenantScoped operations only." }
            checks.features.requireEnabled(feature, checks.tenantFeatures.overrides(tenant)[feature])
        }
    }

    private sealed interface Authentication {
        data object Anonymous : Authentication

        data object Invalid : Authentication

        data class Valid(
            val caller: Caller,
        ) : Authentication
    }

    private fun authenticate(request: HttpServletRequest): Authentication {
        val header = request.getHeader("Authorization") ?: return Authentication.Anonymous
        if (!header.startsWith(BEARER, ignoreCase = true)) return Authentication.Invalid
        val token = header.substring(BEARER.length).trim()
        if (token.isEmpty()) return Authentication.Invalid
        return checks.authenticator.authenticate(token)?.let(Authentication::Valid) ?: Authentication.Invalid
    }

    private fun resolve(
        request: HttpServletRequest,
        caller: Caller?,
        tenancy: Tenancy,
    ): TenantResolution {
        val signals =
            TenantSignals(
                authenticated = caller != null,
                tokenTenantId = caller?.takeUnless { it.isHost }?.tenantId,
                header = request.getHeader(TenantResolver.HEADER_NAME),
                hostName = request.serverName,
            )
        return TenantResolver.resolve(signals, tenancy, checks.directory, checks.tenancy) { caller != null && canSwitchTenants(caller) }
    }

    // Without the tenants module the permission does not exist, so nobody may switch.
    private fun canSwitchTenants(caller: Caller): Boolean =
        caller.isHost && SWITCH in checks.permissions && checks.access.holds(caller, null, SWITCH)

    // Operator access to a tenant is never allowed to go unrecorded: the request fails when the entry cannot be saved. It
    // is recorded once the switching permission has passed and the tenant is resolved, before the operation's own
    // checks (spec/audit.md section 1): the entry records the switch, not the outcome of the request.
    @Suppress("TooGenericExceptionCaught")
    private fun acceptedSwitch(
        caller: Caller?,
        tenantId: UUID?,
        operation: OperationRequirements?,
    ): Boolean {
        if (caller == null || !caller.isHost || tenantId == null) return true
        val auditor = checks.audit.tenantSwitches ?: return true
        return try {
            auditor.recordAccepted(caller, tenantId, operation?.operationId)
            true
        } catch (exception: RuntimeException) {
            log.log(System.Logger.Level.ERROR, "The tenant switch of a host principal could not be recorded; the request fails", exception)
            false
        }
    }

    // Recorded after the response, off the request's path, so the response does not depend on whether the tenant exists.
    private fun refusedSwitch(
        request: HttpServletRequest,
        caller: Caller,
        operation: OperationRequirements?,
    ) {
        val auditor = checks.audit.tenantSwitches ?: return
        val header = request.getHeader(TenantResolver.HEADER_NAME)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val named = NamedTenant(header, TenantResolver.hostLabel(request.serverName, checks.tenancy))
        RequestTrace.inBackground(request) { auditor.recordRefused(caller, named, operation?.operationId) }
    }

    private fun record(attempt: DeniedAttempt) {
        checks.audit.denied?.record(attempt)
    }

    private fun problemOf(error: TenantError): Problem =
        if (error.parameter != null) {
            Problem.validation(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(error.parameter!!)))
        } else {
            Problem(PlatformErrors.ALL.single { it.code.value == error.code })
        }

    public companion object {
        private const val BEARER = "Bearer "
        private val SWITCH = PermissionName("Tenants.Tenants.Switch")
        private val OPERATION: String = OperationRequirements::class.java.name

        /** The operation of [request], as the filter found it, for the filters that run inside it. */
        public fun operationOf(request: HttpServletRequest): OperationRequirements? =
            request.getAttribute(OPERATION) as? OperationRequirements
    }
}
