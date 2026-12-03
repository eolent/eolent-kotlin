package com.eolentislabs.eolent.tenants.application

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.tenants.domain.TenantSlugRules
import java.time.Duration
import java.util.UUID

/** The first administrator named when a tenant is created. */
public data class AdministratorRequest(
    val email: String,
)

/** The request to create a tenant. */
public data class CreateTenant(
    val slug: String?,
    val name: String?,
    val administrator: AdministratorRequest? = null,
)

/** A change of a tenant (JSON Merge Patch): a null property is left alone. */
public data class UpdateTenant(
    val name: String? = null,
    val slug: String? = null,
)

/** The limits of the tenant's texts. */
public object TenantRuleLimits {
    public const val NAME_LENGTH: Int = 200
    public const val EMAIL_LENGTH: Int = 254
}

/** The checks of the requests that need no data; every violation is reported at once (hub `spec/error-format.md`). */
internal object TenantValidation {
    // An address with one @, something on both sides and a dot in the domain; the identity module checks it further.
    private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    fun check(request: CreateTenant) {
        val items = mutableListOf<ValidationItem>()
        slug(request.slug, items)
        name(request.name, items)
        request.administrator?.let { email(it.email, items) }
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    fun check(change: UpdateTenant) {
        val items = mutableListOf<ValidationItem>()
        change.slug?.let { slug(it, items) }
        change.name?.let { name(it, items) }
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    private fun slug(
        slug: String?,
        items: MutableList<ValidationItem>,
    ) {
        // A missing slug is not a valid one: Invalid, as for a malformed slug.
        if (!TenantSlugRules.isValid(slug)) items += item(PlatformErrors.Items.INVALID, "/slug")
    }

    private fun name(
        name: String?,
        items: MutableList<ValidationItem>,
    ) {
        when {
            name.isNullOrBlank() -> items += item(PlatformErrors.Items.REQUIRED, "/name")
            name.length > TenantRuleLimits.NAME_LENGTH -> items += item(PlatformErrors.Items.TOO_LONG, "/name")
        }
    }

    private fun email(
        email: String?,
        items: MutableList<ValidationItem>,
    ) {
        when {
            email.isNullOrBlank() -> items += item(PlatformErrors.Items.REQUIRED, "/administrator/email")
            email.length > TenantRuleLimits.EMAIL_LENGTH -> items += item(PlatformErrors.Items.TOO_LONG, "/administrator/email")
            !EMAIL.matches(email.trim()) -> items += item(PlatformErrors.Items.INVALID, "/administrator/email")
        }
    }

    private fun item(
        code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))
}

private const val DEFAULT_DIRECTORY_CACHE_SECONDS = 10L
private const val MAX_DIRECTORY_CACHE_SECONDS = 60L
private const val SLUG_COOLDOWN_MARGIN_SECONDS = 30L
private const val MIN_SLUG_COOLDOWN_SECONDS = 60L
private const val DEFAULT_PENDING_ADMINISTRATOR_HOURS = 24L

/** Settings of the tenants module (`eolent.tenants.*`). */
public data class TenantsOptions(
    /**
     * How long tenant resolution may use what it read about a tenant; 0 to 60 seconds. A change made on this instance
     * takes effect here at once; one made on another instance (a suspension, a rename) takes effect here within this
     * time, so with several instances a suspended tenant's users may still be served for up to this long.
     */
    val directoryCacheDuration: Duration = Duration.ofSeconds(DEFAULT_DIRECTORY_CACHE_SECONDS),
    /**
     * How long a slug that a rename gave up stays taken; at least the directory cache plus 30 seconds, so no instance
     * still maps it to the old tenant when another takes it. Null: that minimum, and at least a minute.
     */
    val slugReuseCooldown: Duration? = null,
    /** How long the address of a new tenant's first administrator waits for the identity module. */
    val pendingAdministratorLifetime: Duration = Duration.ofHours(DEFAULT_PENDING_ADMINISTRATOR_HOURS),
) {
    init {
        require(!directoryCacheDuration.isNegative && directoryCacheDuration <= Duration.ofSeconds(MAX_DIRECTORY_CACHE_SECONDS)) {
            "eolent.tenants.directory-cache-duration must be between 0 and 60 seconds."
        }
        require(slugReuseCooldown == null || slugReuseCooldown >= minimumCooldown()) {
            "eolent.tenants.slug-reuse-cooldown must be at least the directory cache duration plus 30 seconds."
        }
        require(!pendingAdministratorLifetime.isNegative && !pendingAdministratorLifetime.isZero) {
            "eolent.tenants.pending-administrator-lifetime must be positive."
        }
    }

    /** The cooldown in effect. */
    public val effectiveSlugReuseCooldown: Duration
        get() = slugReuseCooldown ?: maxOf(Duration.ofSeconds(MIN_SLUG_COOLDOWN_SECONDS), minimumCooldown())

    private fun minimumCooldown(): Duration = directoryCacheDuration + Duration.ofSeconds(SLUG_COOLDOWN_MARGIN_SECONDS)
}

/** A tenant the deployment must have: created at startup when missing (a single-tenant deployment, a sample). */
public data class TenantSeed(
    val id: UUID?,
    val slug: String,
    val name: String,
    val administratorEmail: String? = null,
)
