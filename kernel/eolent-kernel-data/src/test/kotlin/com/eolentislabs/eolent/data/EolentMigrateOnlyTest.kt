package com.eolentislabs.eolent.data

import org.springframework.boot.SpringApplication
import org.springframework.core.env.StandardEnvironment
import org.springframework.mock.env.MockPropertySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The one-shot migration step takes a free port and no outbox or job loop, and only while it is asked for. */
class EolentMigrateOnlyTest {
    private fun environment(vararg properties: Pair<String, String>): StandardEnvironment =
        StandardEnvironment().apply {
            propertySources.addFirst(MockPropertySource().apply { properties.forEach { (k, v) -> setProperty(k, v) } })
            EolentMigrateOnly().postProcessEnvironment(this, SpringApplication())
        }

    @Test
    fun `migrate-only takes a free port and stops the outbox and job loops, over the application's settings`() {
        val env = environment("eolent.data.migrate-only" to "true", "server.port" to "8080", "eolent.data.outbox.dispatch" to "true")
        assertEquals("0", env.getProperty("server.port"))
        assertEquals("false", env.getProperty("eolent.data.outbox.dispatch"))
        assertEquals("false", env.getProperty("eolent.jobs.enabled"))
        assertNull(env.getProperty("eolent.data.migrate"), "the migrations themselves stay on")
    }

    @Test
    fun `without it nothing changes`() {
        val env = environment("server.port" to "8080")
        assertEquals("8080", env.getProperty("server.port"))
        assertNull(env.getProperty("eolent.data.outbox.dispatch"))
    }
}
