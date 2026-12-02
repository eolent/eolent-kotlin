package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OperationRegistryTest {
    private val registry =
        OperationRegistry(
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """
                        { "manifestVersion": "0.2", "name": "parts", "version": "1.0.0",
                          "operations": [{ "operationId": "partsPartsList", "method": "GET", "path": "/api/v1/parts" }] }
                        """,
                        "parts",
                    ),
                ),
            ),
        )

    @Suppress("unused")
    class Handlers {
        @EolentOperation("partsPartsList")
        fun marked() = Unit

        fun unmarked() = Unit

        @EolentOperation("partsPartsGone")
        fun unknown() = Unit
    }

    private fun handler(
        name: String,
        method: RequestMethod?,
        path: String,
    ) = RequestMappingInfo.paths(path).apply { method?.let { methods(it) } }.build() to
        HandlerMethod(Handlers(), Handlers::class.java.getMethod(name))

    @Test
    fun `a handler is checked against the operation it marks, and one that answers an operation unmarked is refused`() {
        assertEquals(emptyList(), registry.problems(mapOf(handler("marked", RequestMethod.GET, "/api/v1/parts"))))
        assertTrue(
            registry.problems(mapOf(handler("marked", RequestMethod.POST, "/api/v1/parts"))).single().contains("but partsPartsList is GET"),
        )
        assertTrue(
            registry
                .problems(
                    mapOf(handler("unmarked", RequestMethod.GET, "/api/v1/parts")),
                ).single()
                .contains("is not marked @EolentOperation"),
        )
        assertEquals(emptyList(), registry.problems(mapOf(handler("unmarked", RequestMethod.GET, "/api/v1/other"))))
        // A mapping with no method answers every method, the manifest's included.
        assertTrue(registry.problems(mapOf(handler("unmarked", null, "/api/v1/parts"))).single().contains("is not marked @EolentOperation"))
        assertTrue(registry.problems(mapOf(handler("marked", null, "/api/v1/parts"))).single().contains("but partsPartsList is GET"))
        // While no marked handler serves the operation, an unmarked pattern that matches its path would answer it.
        assertTrue(registry.problems(mapOf(handler("unmarked", RequestMethod.GET, "/api/v1/{anything}"))).single().contains("not marked"))
        assertEquals(
            emptyList(),
            registry.problems(
                mapOf(handler("marked", RequestMethod.GET, "/api/v1/parts"), handler("unmarked", RequestMethod.GET, "/api/v1/{anything}")),
            ),
        )
        assertTrue(
            registry
                .problems(
                    mapOf(handler("unknown", RequestMethod.GET, "/api/v1/x")),
                ).single()
                .contains("which no installed module declares"),
        )
    }
}
