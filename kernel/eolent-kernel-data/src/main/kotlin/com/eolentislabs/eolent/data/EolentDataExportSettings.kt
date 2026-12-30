package com.eolentislabs.eolent.data

import org.springframework.boot.EnvironmentPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * While the host only writes its API description (`eolent.openapi.export`, see eolent-kernel-web), the data layer never
 * touches a database: no Flyway, no kernel or module migrations, no outbox loop, no job scheduler, no JDBC metadata for
 * Hibernate, and the vendor and dialect come from the JDBC URL. These settings win over the application's own, because the export must not
 * reach a database whatever the application says; they apply only while exporting.
 */
public class EolentDataExportSettings : EnvironmentPostProcessor {
    override fun postProcessEnvironment(
        environment: ConfigurableEnvironment,
        application: SpringApplication,
    ) {
        if (environment.getProperty(EXPORT).isNullOrBlank()) return
        val url = environment.getProperty("spring.datasource.url").orEmpty()
        val vendor =
            SqlVendor.ofUrl(url)
                ?: error(
                    "The API description export takes the database from spring.datasource.url (jdbc:postgresql: or jdbc:mysql:): '$url'.",
                )
        val settings =
            mapOf(
                "eolent.data.vendor" to vendor.folder,
                "eolent.data.migrate" to "false",
                "eolent.data.outbox.dispatch" to "false",
                "eolent.jobs.enabled" to "false",
                "spring.flyway.enabled" to "false",
                "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access" to "false",
                "spring.jpa.database-platform" to DIALECTS.getValue(vendor),
            )
        environment.propertySources.addFirst(MapPropertySource("eolentOpenApiExportData", settings))
    }

    private companion object {
        const val EXPORT = "eolent.openapi.export"
        val DIALECTS =
            mapOf(
                SqlVendor.POSTGRESQL to "org.hibernate.dialect.PostgreSQLDialect",
                SqlVendor.MYSQL to "org.hibernate.dialect.MySQLDialect",
            )
    }
}
