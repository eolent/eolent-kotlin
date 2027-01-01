package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/** The module of the bound-tenant contracts. */
@TestConfiguration(proxyBeanMethods = false)
open class ShopModules {
    @Bean
    open fun shopModuleSet(): ModuleSet =
        ModuleSet.of(
            // With the contract's own modules: the application's lines classes and soft-delete targets are theirs.
            ContractApp.CONTRACT_MODULES.manifests +
                ManifestReader.read(
                    """
                    { "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                      "entities": [{ "name": "Product", "tenancy": "boundTenant" }] }
                    """,
                    "shop",
                ),
        )
}
