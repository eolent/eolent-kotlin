package com.eolentislabs.eolent.data

import org.flywaydb.core.Flyway
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import javax.sql.DataSource

/**
 * The tables the kernel owns (`eolent_outbox` and the ones later phases add), migrated by Flyway from
 * `classpath:db/eolent/<vendor>`, which `eolent-kernel-data-postgresql` and `eolent-kernel-data-mysql` ship. They have a
 * history table of their own, `eolent_schema_history`, so the application's own migrations and their numbering are
 * untouched; the application's history table stays Flyway's default.
 */
public class EolentSchema(
    private val dataSource: DataSource,
    public val vendor: SqlVendor,
) {
    /** Migrates the kernel's tables to the version the classpath carries. */
    public fun migrate() {
        val location = "db/eolent/${vendor.folder}"
        val found = PathMatchingResourcePatternResolver().getResources("classpath*:$location/V*.sql")
        check(found.isNotEmpty()) {
            "No migrations of the kernel's tables for ${vendor.name} at classpath:$location: add the dependency " +
                "com.eolentislabs.eolent:eolent-kernel-data-${vendor.folder}."
        }
        Flyway
            .configure()
            .dataSource(dataSource)
            .locations("classpath:$location")
            .table(HISTORY_TABLE)
            // The schema already holds the application's tables; the kernel's history starts empty below version 1.
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .load()
            .migrate()
    }

    public companion object {
        public const val HISTORY_TABLE: String = "eolent_schema_history"
    }
}
