package com.eolentislabs.eolent.web.openapi

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.DefaultPropertiesPropertySource
import org.springframework.core.env.ConfigurableEnvironment

/**
 * The defaults of the API (hub `spec/api-conventions.md`): the description is OpenAPI 3.1, served as JSON at
 * `/openapi/v1.json` (section 1), and Tomcat accepts the brackets of list parameters. They are defaults: the
 * application's own properties win.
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
                // List parameters are `filter[name]` (spec/api-conventions.md section 5); Tomcat refuses unencoded
                // brackets in a query unless told otherwise, with an HTML page instead of a problem.
                "server.tomcat.relaxed-query-chars" to "[,]",
            ),
            environment.propertySources,
        )
        // Exporting the description (EolentOpenApiExport): a free port, so it runs next to a host that is up, and no banner.
        if (!environment.getProperty("eolent.openapi.export").isNullOrBlank()) {
            environment.propertySources.addFirst(
                org.springframework.core.env.MapPropertySource(
                    "eolentOpenApiExport",
                    mapOf("server.port" to "0", "spring.main.banner-mode" to "off"),
                ),
            )
        }
    }
}
