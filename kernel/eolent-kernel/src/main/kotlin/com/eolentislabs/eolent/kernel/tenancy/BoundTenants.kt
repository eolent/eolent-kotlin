package com.eolentislabs.eolent.kernel.tenancy

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import java.util.UUID

/**
 * The bound tenants of a deployment (hub `spec/tenancy.md` section 4): the setting `eolent.bound-tenants.<module>`, the
 * tenant's id, and for a module without one the built-in tenant of a `single` deployment. A value that is not the id of a
 * tenant is refused.
 */
public class ConfiguredBoundTenants(
    values: Map<String, String>,
    private val builtInTenantId: () -> UUID?,
) : BoundTenantProvider {
    private val configured: Map<String, UUID> =
        values.filterValues { it.isNotBlank() }.mapValues { (module, text) ->
            requireNotNull(runCatching { UUID.fromString(text.trim()) }.getOrNull()?.takeIf { it != UUID(0, 0) }) {
                "$SETTING.$module must be the id (a UUID) of a tenant, not '$text'."
            }
        }

    override fun boundTenant(module: String): UUID? = configured[module] ?: builtInTenantId()

    public companion object {
        /** The setting that holds the bound tenant of each module, by the module's manifest name. */
        public const val SETTING: String = "eolent.bound-tenants"
    }
}

/** The modules of an application that have `boundTenant` entities. */
public object BoundTenants {
    public fun modules(modules: ModuleSet): List<String> =
        modules.manifests.filter { manifest -> manifest.entities.any { it.boundTenant } }.map { it.name }

    /** An application whose modules declare `boundTenant` entities and whose bound tenant is not known does not start. */
    public fun require(
        modules: ModuleSet,
        provider: BoundTenantProvider,
    ) {
        val missing = modules(modules).filter { provider.boundTenant(it) == null }
        check(missing.isEmpty()) {
            "No bound tenant for the boundTenant entities of ${missing.joinToString { "module \"$it\"" }}: set " +
                "${ConfiguredBoundTenants.SETTING}.<module> to the tenant's id (a single deployment uses its built-in tenant)."
        }
    }
}
