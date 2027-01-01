package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BoundTableReadinessTest {
    private val modules =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """
                    { "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                      "entities": [{ "name": "Product", "tenancy": "boundTenant" }] }
                    """,
                    "shop",
                ),
            ),
        )

    private class Messages : Handler() {
        val messages = mutableListOf<String>()

        override fun publish(record: LogRecord) {
            messages += record.message
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    @Test
    fun `a probe that fails the same way again is not logged again`() {
        val tenant = UUID.randomUUID()
        val directory =
            object : TenantDirectory {
                override fun findById(id: UUID): TenantInfo? = null

                override fun findBySlug(slug: String): TenantInfo? = null
            }
        val readiness = BoundTableReadiness({ modules }, { tenant }, { directory }, { null })
        val log = Messages()
        val logger = Logger.getLogger(BoundTableReadiness::class.java.name)
        logger.addHandler(log)
        try {
            repeat(3) { assertFalse(readiness.isReady()) }
        } finally {
            logger.removeHandler(log)
        }

        assertEquals(1, log.messages.size, log.messages.toString())
    }
}
