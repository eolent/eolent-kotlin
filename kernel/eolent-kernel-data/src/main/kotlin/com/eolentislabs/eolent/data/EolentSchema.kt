package com.eolentislabs.eolent.data

import org.flywaydb.core.Flyway
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import java.sql.SQLException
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
    /** The tables of the installed modules, migrated after the kernel's. */
    private val modules: List<ModuleSchema> = emptyList(),
) {
    /** Migrates the kernel's tables, then each module's, to the versions the classpath carries. */
    public fun migrate() {
        val location = "db/eolent/${vendor.folder}"
        check(PathMatchingResourcePatternResolver().getResources("classpath*:$location/V*.sql").isNotEmpty()) {
            "No migrations of the kernel's tables for ${vendor.name} at classpath:$location: add the dependency " +
                "com.eolentislabs.eolent:eolent-kernel-data-${vendor.folder}."
        }
        migrate(location, HISTORY_TABLE)
        for (module in modules.sortedBy { it.name }) {
            val moduleLocation = "${ModuleSchema.ROOT}/${module.name}/${vendor.folder}"
            check(PathMatchingResourcePatternResolver().getResources("classpath*:$moduleLocation/V*.sql").isNotEmpty()) {
                "The module \"${module.name}\" has no migrations for ${vendor.name} at classpath:$moduleLocation."
            }
            migrate(moduleLocation, "eolent_${module.name}_schema_history")
        }
    }

    /**
     * For a host whose migrations run as a step of their own (`eolent.data.migrate=false`): fails when the table that every
     * delete needs is missing, so the start says what is wrong and not a later delete.
     */
    internal fun requireMarkTable() {
        try {
            dataSource.connection.use { connection ->
                connection.createStatement().use { it.executeQuery("select 1 from eolent_load_mark where 1 = 0").close() }
            }
        } catch (missing: SQLException) {
            if (missing.sqlState !in NO_SUCH_TABLE) throw missing
            error(
                "The table eolent_load_mark is missing: the migrations of the kernel's tables of this version have not run. " +
                    "Run them before the host starts (--eolent.data.migrate-only=true), or leave eolent.data.migrate on.",
            )
        }
    }

    private fun migrate(
        location: String,
        historyTable: String,
    ) {
        Flyway
            .configure()
            .dataSource(dataSource)
            .locations("classpath:$location")
            .table(historyTable)
            // The schema already holds other tables; this history starts empty below version 1.
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .load()
            .migrate()
    }

    public companion object {
        public const val HISTORY_TABLE: String = "eolent_schema_history"

        // PostgreSQL, MySQL.
        private val NO_SUCH_TABLE = setOf("42P01", "42S02")
    }
}

/**
 * The tables of a module, which its infrastructure declares as a bean. Its migrations are plain SQL per vendor at
 * `db/eolent-modules/<name>/<vendor>` (`postgresql`, `mysql`), with a history of their own, `eolent_<name>_schema_history`,
 * so every module numbers its versions from 1. Applied after the kernel's tables, in the order of the names.
 */
public data class ModuleSchema(
    val name: String,
) {
    init {
        require(name.matches(Regex("[a-z][a-z0-9_]*"))) { "A module schema name is lowercase letters, digits and underscores: $name" }
    }

    public companion object {
        public const val ROOT: String = "db/eolent-modules"
    }
}
