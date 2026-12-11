package com.eolentislabs.eolent.samples.conformance

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment

/**
 * Leaves the tenants module's auto-configuration out of a host that runs `eolent.tenancy.mode=single` (the profile `single`),
 * which refuses the module: the sample's jar carries it for its multi deployment. It stands in for an application that
 * does not depend on the module at all, which is what `eolent new` writes in `single`. (Not `spring.autoconfigure.exclude`:
 * this sample host does not start with that property set.) Registered in META-INF/spring.factories.
 */
class WithoutTenantsModule :
    AutoConfigurationImportFilter,
    EnvironmentAware {
    private var single = false

    override fun setEnvironment(environment: Environment) {
        single = environment.getProperty("eolent.tenancy.mode") == "single"
    }

    override fun match(
        autoConfigurationClasses: Array<String?>,
        autoConfigurationMetadata: AutoConfigurationMetadata,
    ): BooleanArray = BooleanArray(autoConfigurationClasses.size) { !(single && autoConfigurationClasses[it] == TENANTS) }

    private companion object {
        const val TENANTS = "com.eolentislabs.eolent.tenants.api.TenantsAutoConfiguration"
    }
}
