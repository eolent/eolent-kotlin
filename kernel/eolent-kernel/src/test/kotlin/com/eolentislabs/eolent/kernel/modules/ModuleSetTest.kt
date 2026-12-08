package com.eolentislabs.eolent.kernel.modules

import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.manifest.ManifestDependency
import com.eolentislabs.eolent.kernel.manifest.ManifestException
import com.eolentislabs.eolent.kernel.manifest.ManifestOptions
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModuleSetTest {
    private fun example(name: String): ModuleManifest =
        assertNotNull(javaClass.getResourceAsStream("/hub-examples/$name")).let { ManifestReader.read(it, name) }

    private fun module(
        name: String,
        version: String = "1.0.0",
        body: String = "",
    ): ModuleManifest =
        ManifestReader.read(
            """{ "manifestVersion": "0.2", "name": "$name", "version": "$version"${if (body.isBlank()) "" else ", $body"} }""",
            name,
        )

    private fun depends(vararg on: Pair<String, String?>): String =
        """"dependencies": [${on.joinToString { (name, range) ->
            if (range == null) """{ "name": "$name" }""" else """{ "name": "$name", "versionRange": "$range" }"""
        }}]"""

    private fun problems(vararg manifests: ModuleManifest): List<String> =
        assertFailsWith<ManifestException> { ModuleSet.of(manifests.toList()) }
            .also { assertEquals(ModuleSet.SUBJECT, it.source) }
            .problems

    private fun assertProblem(
        expected: String,
        vararg manifests: ModuleManifest,
    ) {
        val problems = problems(*manifests)
        assertTrue(problems.any { expected in it }, "expected a problem containing <$expected>, got $problems")
    }

    @Test
    fun `the hub examples form a set, in dependency order, with their catalogs`() {
        val names = listOf("identity.module.json", "audit.module.json", "localization.module.json", "tenants.module.json")
        val set = ModuleSet.of(names.map(::example))
        val order = set.manifests.map { it.name }
        // identity depends on tenants, so tenants comes first although it was given last.
        assertTrue(order.indexOf("tenants") < order.indexOf("identity"), order.toString())
        assertTrue(PermissionName("Identity.Users.Create") in set.permissions)
        assertEquals(
            FeatureName("Identity.TwoFactor"),
            set.features.all
                .single { it.name.module == "Identity" }
                .name,
        )
        assertEquals(409, set.errors.type(ErrorCode("Identity.Users.EmailTaken")).status)
        assertNotNull(set.find("tenants"))
        assertNull(set.find("billing"))
    }

    @Test
    fun `the order is stable, the given order except that dependencies come first`() {
        val set = ModuleSet.of(listOf(module("c", body = depends("a" to null)), module("b"), module("a")))
        assertEquals(listOf("b", "a", "c"), set.manifests.map { it.name })
    }

    @Test
    fun `a module is added once`() {
        assertProblem("module \"a\" is added more than once", module("a"), module("a"))
    }

    @Test
    fun `dependencies are installed, in a version their range accepts, and not the module itself`() {
        assertProblem("depends on \"missing\", which is not installed", module("a", body = depends("missing" to null)))
        assertProblem("module \"a\" depends on itself", module("a", body = depends("a" to null)))
        assertProblem(
            "module \"a\" needs \"b\" >=2.0.0, but version 1.5.0 is installed",
            module("a", body = depends("b" to ">=2.0.0")),
            module("b", "1.5.0"),
        )
        ModuleSet.of(listOf(module("a", body = depends("b" to ">=1.0.0 <2.0.0")), module("b", "1.5.0")))
    }

    @Test
    fun `an optional dependency may be missing, and when installed its range and order hold`() {
        val optional = """"dependencies": [{ "name": "b", "versionRange": ">=2.0.0", "optional": true }]"""
        ModuleSet.of(listOf(module("a", body = optional)))
        assertProblem(
            "module \"a\" needs \"b\" >=2.0.0, but version 1.5.0 is installed",
            module("a", body = optional),
            module("b", "1.5.0"),
        )
        assertEquals(listOf("b", "a"), ModuleSet.of(listOf(module("a", body = optional), module("b", "2.1.0"))).manifests.map { it.name })
    }

    @Test
    fun `an unsatisfied pre-release gets a hint`() {
        val problem = problems(module("a", body = depends("b" to ">=0.1.0")), module("b", "0.1.0-alpha.1")).single()
        assertTrue("pre-release bound" in problem, problem)
    }

    @Test
    fun `a hand-built manifest with an unreadable range is refused`() {
        val bad = module("a").copy(dependencies = listOf(ManifestDependency("b", "^1.0.0")))
        assertProblem("has the dependency range \"^1.0.0\", which is not one", bad, module("b"))
    }

    @Test
    fun `a hand-built manifest is checked like a read one`() {
        val read = module("billing", body = """"errors": [{ "code": "Billing.Taken", "status": 409 }]""")
        assertProblem("module \"billing\": duplicate error code \"Billing.Taken\"", read.copy(errors = read.errors + read.errors))
        val audited = module("audited", body = """"entities": [{ "name": "Entry" }]""")
        val withReads = audited.copy(entities = audited.entities.map { it.copy(auditReads = true) })
        assertProblem("sets auditReads", withReads)
        ModuleSet.of(listOf(withReads), ManifestOptions(supportsAuditReads = true))
    }

    @Test
    fun `a dependency cycle is refused`() {
        assertProblem(
            "cycle (or on one that does): \"a\", \"b\", \"c\"",
            module("a", body = depends("b" to null)),
            module("b", body = depends("a" to null)),
            module("c", body = depends("a" to null)),
        )
    }

    @Test
    fun `modules whose names give the same prefix cannot be installed together`() {
        assertProblem("same camelCase prefix \"userAdmin\"", module("user-admin"), module("user.admin"))
        assertProblem("same PascalCase prefix \"A1\"", module("a-1"), module("a1"))
    }

    @Test
    fun `a name declared by one module is not declared by another`() {
        // Each module's names start with its own prefix, so a clash needs modules that share a prefix only partly:
        // billing declares Billing.Invoices.Read, which billing.invoices declares too.
        val billing = module("billing", body = """"permissions": [{ "name": "Billing.Invoices.Read" }]""")
        val invoices = module("billing.invoices", body = """"permissions": [{ "name": "Billing.Invoices.Read" }]""")
        assertProblem("permission \"Billing.Invoices.Read\" is declared by both \"billing\" and \"billing.invoices\"", billing, invoices)

        val path = """{ "operationId": "%s", "method": "GET", "path": "/api/v1/things" }"""
        assertProblem(
            "method and path \"GET /api/v1/things\" is declared by both \"a\" and \"b\"",
            module("a", body = """"operations": [${path.format("aThingsList")}]"""),
            module("b", body = """"operations": [${path.format("bThingsList")}]"""),
        )
    }

    @Test
    fun `every problem of the set is listed at once`() {
        val problems = problems(module("a", body = depends("x" to null)), module("b", body = depends("y" to null)))
        assertEquals(2, problems.size, problems.toString())
    }

    @Test
    fun `an error code that no module declares is refused`() {
        val set = ModuleSet.of(listOf(module("a")))
        assertFailsWith<IllegalArgumentException> { set.errors.type(ErrorCode("A.Missing")) }
        assertTrue(ErrorCode("A.Missing") !in set.errors)
    }
}
