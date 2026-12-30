package com.eolentislabs.eolent.data

import org.springframework.boot.SpringApplication
import org.springframework.core.env.StandardEnvironment
import org.springframework.mock.env.MockPropertySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The export of the API description never reaches a database: these settings win while it runs, and only then. */
class EolentDataExportSettingsTest {
    private fun environment(vararg properties: Pair<String, String>): StandardEnvironment =
        StandardEnvironment().apply {
            propertySources.addFirst(MockPropertySource().apply { properties.forEach { (k, v) -> setProperty(k, v) } })
            EolentDataExportSettings().postProcessEnvironment(this, SpringApplication())
        }

    @Test
    fun `while exporting, nothing that connects runs and the vendor comes from the URL`() {
        val env =
            environment(
                "eolent.openapi.export" to "build/openapi/v1.json",
                "spring.datasource.url" to "jdbc:mysql://db:3306/shop",
                "eolent.data.migrate" to "true",
            )
        assertEquals("mysql", env.getProperty("eolent.data.vendor"))
        assertEquals("false", env.getProperty("eolent.data.migrate"), "the export wins over the application's own setting")
        assertEquals("false", env.getProperty("eolent.data.outbox.dispatch"))
        assertEquals("false", env.getProperty("eolent.jobs.enabled"))
        assertEquals("false", env.getProperty("spring.flyway.enabled"))
        assertEquals("false", env.getProperty("spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access"))
        assertEquals("org.hibernate.dialect.MySQLDialect", env.getProperty("spring.jpa.database-platform"))
    }

    @Test
    fun `without the export nothing changes`() {
        val env = environment("spring.datasource.url" to "jdbc:postgresql://db/app")
        assertNull(env.getProperty("eolent.data.vendor"))
        assertNull(env.getProperty("spring.flyway.enabled"))
    }

    @Test
    fun `an export needs a PostgreSQL or MySQL URL`() {
        assertFailsWith<IllegalStateException> {
            environment("eolent.openapi.export" to "x.json", "spring.datasource.url" to "jdbc:h2:mem:x")
        }
    }

    @Test
    fun `vendors by name and by URL`() {
        assertEquals(SqlVendor.POSTGRESQL, SqlVendor.named("PostgreSQL"))
        assertEquals(SqlVendor.MYSQL, SqlVendor.ofUrl("jdbc:mysql://localhost/x"))
        assertNull(SqlVendor.ofUrl("jdbc:mariadb://localhost/x"))
        assertFailsWith<IllegalArgumentException> { SqlVendor.named("oracle") }
    }
}
