package com.eolentislabs.eolent.data

import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import kotlin.test.Test
import kotlin.test.assertNull

/** The test settings name no database: a test that gives none reaches none of this machine, it fails for want of one. */
class NoDefaultDatabaseTest {
    private class Settings

    @Test
    fun `the test settings give no database address`() {
        SpringApplicationBuilder(Settings::class.java).web(WebApplicationType.NONE).run().use {
            assertNull(it.environment.getProperty("spring.datasource.url"))
        }
    }
}
