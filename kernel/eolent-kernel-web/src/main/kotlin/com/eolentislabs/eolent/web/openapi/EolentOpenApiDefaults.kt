package com.eolentislabs.eolent.web.openapi

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.DefaultPropertiesPropertySource
import org.springframework.core.env.ConfigurableEnvironment

/**
 * The defaults of the description (hub `spec/api-conventions.md` section 1): OpenAPI 3.1, served as JSON at
 * `/openapi/v1.json`. They are defaults: the application's own properties win.
 */
public class EolentOpenApiDefaults : EnvironmentPostProcessor {
    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        DefaultPropertiesPropertySource.addOrMerge(
            mapOf(
                "springdoc.api-docs.path" to "/openapi/v1.json",
                "springdoc.api-docs.version" to "openapi_3_1",
            ),
            environment.propertySources,
        )
    }
}
