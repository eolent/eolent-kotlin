package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.web.api.EolentBulk
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import kotlin.test.Test
import kotlin.test.assertTrue

class BulkOperationRegistryTest {
    private val registry =
        OperationRegistry(
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """
                        { "manifestVersion": "0.2", "name": "parts", "version": "1.0.0",
                          "entities": [{ "name": "Part" }],
                          "operations": [{ "operationId": "partsPartsDeleteMany", "method": "POST",
                                           "path": "/api/v1/parts/delete-many", "entity": "Part" }] }
                        """,
                        "parts",
                    ),
                ),
            ),
        )

    @Suppress("unused")
    class Handlers {
        @EolentBulk
        @EolentOperation("partsPartsDeleteMany")
        fun withoutPermission() = Unit
    }

    @Test
    fun `a wrong operation over many records is found at start, not by a request`() {
        val mapping = RequestMappingInfo.paths("/api/v1/parts/delete-many").methods(RequestMethod.POST).build()
        val handler = HandlerMethod(Handlers(), Handlers::class.java.getMethod("withoutPermission"))

        assertTrue(registry.problems(mapOf(mapping to handler)).single().contains("alsoRequires"))
    }
}
