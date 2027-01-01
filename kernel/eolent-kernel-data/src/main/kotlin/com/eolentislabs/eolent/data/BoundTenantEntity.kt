package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.BoundTenants
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityListeners
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.PrePersist
import jakarta.persistence.PreRemove
import jakarta.persistence.PreUpdate
import org.hibernate.annotations.FilterDef
import org.hibernate.annotations.ParamDef
import org.springframework.beans.factory.ObjectProvider
import java.util.function.Supplier

/** The filter that confines a [BoundTenantEntity] to its module's bound tenant. */
public object BoundFilters {
    public const val TENANT: String = "eolentBoundTenant"
}

/** The module whose bound tenant the rows of a [BoundTenantEntity] belong to; the same name as in the class's filter. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
public annotation class BoundTenant(
    val module: String,
)

/**
 * The base of an entity whose manifest `tenancy` is `boundTenant` (hub `spec/tenancy.md` section 4, ADR 0017): the table
 * has no tenant column and every row belongs to the one tenant the deployment binds to the module. It is also the base of
 * the further tables of such a record. The class names its module twice:
 *
 * ```
 * @Entity
 * @Table(name = "products")
 * @BoundTenant("shop")
 * @Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
 * class Product : BoundTenantEntity()
 * ```
 *
 * In any other tenant every statement Hibernate generates finds none of the rows, and adding, changing or removing one is
 * `403 Eolent.Forbidden`; with no tenant a statement fails. An application with a class whose two names are missing or
 * differ does not start. Native SQL and plain JDBC bypass all of this.
 */
@FilterDef(
    name = BoundFilters.TENANT,
    defaultCondition = "1 = 0",
    autoEnabled = true,
    applyToLoadByKey = true,
    parameters = [ParamDef(name = "modules", type = String::class, resolver = BoundModulesParameter::class)],
)
@MappedSuperclass
@EntityListeners(BoundTenantGuard::class)
public abstract class BoundTenantEntity

/** The modules whose bound tenant is the current tenant. Hibernate makes it as a bean of the application. */
public class BoundModulesParameter(
    private val modules: ObjectProvider<ModuleSet>,
    private val provider: ObjectProvider<BoundTenantProvider>,
) : Supplier<Collection<String>> {
    override fun get(): Collection<String> {
        val tenant = TenantContext.requireTenantId()
        val bound = BoundTenants.modules(modules.getObject()).filter { provider.getObject().boundTenant(it) == tenant }
        // An empty list is not SQL; no module has this name.
        return bound.ifEmpty { listOf("") }
    }
}

/** Refuses a write of a bound-tenant row in another tenant. Hibernate makes it as a bean of the application. */
public class BoundTenantGuard(
    private val provider: ObjectProvider<BoundTenantProvider>,
) {
    @PrePersist
    @PreUpdate
    @PreRemove
    public fun check(entity: Any) {
        val tenant = TenantContext.requireTenantId()
        val module = entity.javaClass.boundModule()
        if (module == null || provider.getObject().boundTenant(module) != tenant) {
            throw PlatformException(PlatformErrors.FORBIDDEN)
        }
        ImportedWrites.mark()
    }
}

// A lazy proxy is a subclass of the entity.
internal fun Class<*>.boundModule(): String? =
    generateSequence<Class<*>>(this) { it.superclass }.firstNotNullOfOrNull { it.getAnnotation(BoundTenant::class.java)?.module }
