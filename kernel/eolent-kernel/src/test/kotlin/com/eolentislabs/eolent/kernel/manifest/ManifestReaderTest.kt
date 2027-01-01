package com.eolentislabs.eolent.kernel.manifest

import com.eolentislabs.eolent.kernel.access.EveryonePermissions
import com.eolentislabs.eolent.kernel.access.FeatureCatalog
import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.FeatureValue
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionDefinition
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ManifestReaderTest {
    private companion object {
        val EXAMPLES =
            listOf(
                "identity.module.json",
                "tenants.module.json",
                "audit.module.json",
                "localization.module.json",
                "jobs.module.json",
                "settings.module.json",
                "webhooks.module.json",
                "mail.module.json",
                "files.module.json",
                "kafka.module.json",
            )
    }

    private fun example(name: String): String =
        assertNotNull(javaClass.getResourceAsStream("/hub-examples/$name"), "missing example $name").use { String(it.readAllBytes()) }

    /** A minimal valid manifest of the module `billing.invoices` with [body] added to it. */
    private fun manifest(body: String = ""): String =
        """{ "manifestVersion": "0.2", "name": "billing.invoices", "version": "1.2.0"${if (body.isBlank()) "" else ", $body"} }"""

    private fun problems(
        json: String,
        options: ManifestOptions = ManifestOptions(),
    ): List<String> = assertFailsWith<ManifestException> { ManifestReader.read(json, "test.json", options) }.problems

    private fun assertProblem(
        expected: String,
        json: String,
    ) {
        val problems = problems(json)
        assertTrue(problems.any { expected in it }, "expected a problem containing <$expected>, got $problems")
    }

    @Test
    fun `the copied hub examples are all tested`() {
        // CI keeps the folder equal to the hub's examples; this keeps the test below covering every file in it.
        val folder = java.io.File(assertNotNull(javaClass.getResource("/hub-examples")).toURI())
        assertEquals(EXAMPLES.sorted(), folder.list()!!.filter { it.endsWith(".module.json") }.sorted())
    }

    @Test
    fun `an empty document is refused as a manifest problem`() {
        for (json in listOf("", "   ", "null")) {
            assertTrue(problems(json).isNotEmpty(), "<$json>")
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "identity.module.json",
            "tenants.module.json",
            "audit.module.json",
            "localization.module.json",
            "jobs.module.json",
            "settings.module.json",
            "webhooks.module.json",
            "mail.module.json",
            "files.module.json",
            "kafka.module.json",
        ],
    )
    fun `every hub example loads`(name: String) {
        val manifest = ManifestReader.read(example(name), name)
        assertEquals(ManifestOptions.SUPPORTED_MANIFEST_VERSION, manifest.manifestVersion)
        // What the kernel builds from a manifest is accepted by its catalogs.
        PermissionCatalog(manifest.permissionDefinitions())
        FeatureCatalog(manifest.featureDefinitions())
        manifest.errorTypes()
    }

    @Test
    fun `the identity example maps to the model`() {
        val manifest = ManifestReader.read(example("identity.module.json"), "identity")
        assertEquals("identity", manifest.name)
        assertEquals(SemanticVersion.parse("0.1.0"), manifest.version)
        assertEquals(listOf(ManifestDependency("tenants", ">=0.1.0 <1.0.0", optional = true)), manifest.dependencies)
        val create = manifest.permissionDefinitions().single { it.name == PermissionName("Identity.Users.Create") }
        assertEquals(PermissionName("Identity.Users"), create.parent)
        assertEquals(FeatureValue.Bool(false), manifest.featureDefinitions().single().default)
        assertEquals(FeatureName("Identity.TwoFactor"), manifest.featureDefinitions().single().name)
        val setting = manifest.settings.single()
        assertEquals(ManifestValue.Integer(12), setting.default)
        assertEquals(ManifestSetting.Scope.TENANT, setting.scope)
        assertEquals(listOf(ErrorType(ErrorCode("Identity.Users.EmailTaken"), 409)), manifest.errorTypes())
        assertEquals(listOf("email"), manifest.errors.single().arguments)
        val user = manifest.entities.first()
        assertEquals(ManifestTenancy.TENANT_SCOPED, user.tenancy)
        assertEquals(listOf("password"), user.sensitiveProperties)
        assertEquals(ManifestEvent.Direction.PUBLISHES, manifest.events.single().direction)
        assertEquals(ManifestAgentTool.Risk.HIGH, manifest.agentTools.single { it.operation == "identityUsersDelete" }.risk)
        assertEquals(
            10L,
            manifest.ui
                ?.menu
                ?.first()
                ?.order,
        )
        assertEquals("en", manifest.localization?.defaultCulture)
        assertEquals("Identity", manifest.pascalName)
    }

    @Test
    fun `defaults of absent properties are the schema's`() {
        val manifest =
            ManifestReader.read(
                manifest(
                    """"entities": [{ "name": "Invoice" }], "settings": [{ "name": "Billing.Invoices.Days", "valueType": "integer" }],
                    "permissions": [{ "name": "Billing.Invoices.Read" }]""",
                ),
                "test",
            )
        val invoice = manifest.entities.single()
        assertEquals(ManifestTenancy.TENANT_SCOPED, invoice.tenancy)
        assertTrue(invoice.auditing)
        assertEquals(false, invoice.auditReads)
        assertEquals(ManifestSetting.Scope.GLOBAL, manifest.settings.single().scope)
        assertEquals(ManifestPermission.Scope.TENANT, manifest.permissions.single().scope)
        assertEquals("Billing.Invoices", manifest.pascalName)
        assertEquals("billingInvoices", manifest.camelName)
    }

    @Test
    fun `invalid JSON, a duplicate key and a schema violation are refused`() {
        assertTrue(problems("{ \"name\": ").single().startsWith("not valid JSON"))
        assertTrue(problems(manifest(""""name": "again"""")).single().startsWith("not valid JSON"))
        assertProblem("version", """{ "manifestVersion": "0.2", "name": "billing" }""")
        assertProblem("color", manifest(""""color": "blue""""))
        assertProblem("manifestVersion", """{ "manifestVersion": "0.1", "name": "billing", "version": "1.0.0" }""")
    }

    @Test
    fun `the problem message names the source and every problem`() {
        val exception =
            assertFailsWith<ManifestException> {
                ManifestReader.read(
                    manifest(""""permissions": [{ "name": "Sales.Read" }, { "name": "Billing.Invoices.read" }]"""),
                    "a.json",
                )
            }
        assertEquals("a.json (module \"billing.invoices\")", exception.source)
        assertEquals(2, exception.problems.size)
        assertTrue(exception.message!!.contains("Sales.Read") && exception.message!!.contains("Billing.Invoices.read"))
    }

    @Test
    fun `names carry the module prefix in PascalCase and avoid the reserved namespaces`() {
        assertProblem(
            "must start with \"Billing.Invoices.\"",
            manifest(""""features": [{ "name": "Billing.Plan", "valueType": "boolean" }]"""),
        )
        assertProblem("PascalCase", manifest(""""settings": [{ "name": "Billing.Invoices.days", "valueType": "integer" }]"""))
        assertProblem("reserved namespace \"eolent\"", """{ "manifestVersion": "0.2", "name": "eolent.core", "version": "1.0.0" }""")
        assertProblem("reserved namespace \"Eolent\"", manifest(""""errors": [{ "code": "Eolent.Billing", "status": 409 }]"""))
        assertProblem("must start with \"Billing.Invoices.\"", manifest(""""errors": [{ "code": "Sales.Taken", "status": 409 }]"""))
        assertProblem(
            "must start with \"billingInvoices\"",
            manifest(""""operations": [{ "operationId": "invoicesList", "method": "GET", "path": "/api/v1/invoices" }]"""),
        )
        assertProblem(
            "must start with \"billing.invoices.\"",
            manifest(
                """"entities": [{ "name": "Invoice" }], "events": [
            { "name": "sales.invoice.created", "direction": "publishes", "entity": "Invoice" }]""",
            ),
        )
    }

    @Test
    fun `a version the schema accepts but SemVer refuses is a manifest problem`() {
        for (version in listOf("1.0.0-01", "99999999999999999999.0.0")) {
            assertProblem(
                "version \"$version\" is not a Semantic Versioning 2.0.0 version",
                """{ "manifestVersion": "0.2", "name": "billing", "version": "$version" }""",
            )
        }
    }

    @Test
    fun `a dependency range that does not parse is a manifest problem`() {
        assertProblem("which is not a version range", manifest(""""dependencies": [{ "name": "tenants", "versionRange": "^1.0.0" }]"""))
    }

    @Test
    fun `an entity with import needs the tenant permission to import it`() {
        val entity = """"entities": [{ "name": "Invoice", "import": true }]"""
        val create =
            """"operations": [{ "operationId": "billingInvoicesCreate", "method": "POST", "path": "/api/v1/invoices",
                "entity": "Invoice", "permission": "Billing.Invoices.Create", "tenancy": "tenantScoped" }]"""

        fun permissions(vararg names: String) =
            names.joinToString(prefix = "\"permissions\": [", postfix = "]") { """{ "name": "$it", "scope": "tenant" }""" }

        val declared = permissions("Billing.Invoices.Create", "Billing.Invoices.Import")
        assertTrue(
            ManifestReader
                .read(manifest("$entity, $create, $declared"), "test")
                .entities
                .single()
                .import,
        )
        assertProblem(
            "entity \"Invoice\" declares import but the module declares no tenant permission \"Billing.Invoices.Import\"",
            manifest("$entity, $create, ${permissions("Billing.Invoices.Create", "Billing.Partners.Import")}"),
        )
        assertProblem("no tenant permission \"Billing.Invoices.<Plural>.Import\"", manifest(entity))
    }

    @Test
    fun `a module error code is 403, 409 or 422`() {
        ManifestReader.read(manifest(""""errors": [{ "code": "Billing.Invoices.Locked", "status": 422 }]"""), "test")
        ManifestReader.read(manifest(""""errors": [{ "code": "Billing.Invoices.OwnRecord", "status": 403 }]"""), "test")
        assertProblem(
            "403 (a rule of the module), 409 or 422",
            manifest(""""errors": [{ "code": "Billing.Invoices.Missing", "status": 404 }]"""),
        )
    }

    @Test
    fun `duplicates are refused`() {
        assertProblem(
            "duplicate permission \"Billing.Invoices.Read\"",
            manifest(""""permissions": [{ "name": "Billing.Invoices.Read" }, { "name": "Billing.Invoices.Read" }]"""),
        )
        assertProblem(
            "duplicate method and path \"GET /api/v1/invoices\"",
            manifest(
                """"operations": [{ "operationId": "billingInvoicesList", "method": "GET", "path": "/api/v1/invoices" },
                { "operationId": "billingInvoicesAll", "method": "GET", "path": "/api/v1/invoices" }]""",
            ),
        )
    }

    @Test
    fun `a default matches its valueType`() {
        assertProblem(
            "does not match its valueType \"boolean\"",
            manifest(""""features": [{ "name": "Billing.Invoices.On", "valueType": "boolean", "default": 1 }]"""),
        )
        assertProblem(
            "does not match its valueType \"integer\"",
            manifest(""""settings": [{ "name": "Billing.Invoices.Days", "valueType": "integer", "default": 1.5 }]"""),
        )
        val manifest =
            ManifestReader.read(
                manifest(
                    """"settings": [{ "name": "Billing.Invoices.Rate", "valueType": "number", "default": 0.25 },
                    { "name": "Billing.Invoices.Days", "valueType": "integer", "default": 30.0 }]""",
                ),
                "test",
            )
        assertEquals(ManifestValue.Number("0.25".toBigDecimal()), manifest.settings[0].default)
        assertEquals(ManifestValue.Integer(30), manifest.settings[1].default)
        assertProblem(
            "does not fit 64 bits",
            manifest(""""settings": [{ "name": "Billing.Invoices.Big", "valueType": "integer", "default": 99999999999999999999 }]"""),
        )
        val big =
            ManifestReader.read(
                manifest(""""settings": [{ "name": "Billing.Invoices.Huge", "valueType": "number", "default": 99999999999999999999 }]"""),
                "test",
            )
        assertEquals(ManifestValue.Number("99999999999999999999".toBigDecimal()), big.settings.single().default)
        assertProblem(
            "feature \"Billing.Invoices.Seats\" has the default 99999999999999999999, which does not fit 64 bits",
            manifest(""""features": [{ "name": "Billing.Invoices.Seats", "valueType": "integer", "default": 99999999999999999999 }]"""),
        )
    }

    // The Everyone role (hub ADR 0038, conformance cases 6, 8 and 9): the property loads, and the checks refuse the rest.
    private fun identity(body: String): String = """{ "manifestVersion": "0.2", "name": "identity", "version": "1.2.0", $body }"""

    @Test
    fun `heldByEveryone is read from a permission on the spec list, and is false by default`() {
        val manifest =
            ManifestReader.read(
                identity(
                    """"permissions": [{ "name": "Identity.People.Read", "heldByEveryone": true }, { "name": "Identity.Users.Read" }]""",
                ),
                "test",
            )
        assertEquals(listOf(true, false), manifest.permissions.map { it.heldByEveryone })
        assertEquals(listOf(true, false), manifest.permissionDefinitions().map { it.heldByEveryone })
        assertEquals(setOf(PermissionName("Identity.People.Read")), PermissionCatalog(manifest.permissionDefinitions()).everyonePermissions)
    }

    @Test
    fun `the list of permissions that may be held by everyone is the spec's`() {
        assertEquals(setOf("Identity.People.Read"), EveryonePermissions.LIST.map { it.value }.toSet())
    }

    @Test
    fun `a host permission cannot be held by everyone`() {
        assertProblem(
            "is held by everyone but has scope \"host\"",
            identity(""""permissions": [{ "name": "Identity.People.Read", "scope": "host", "heldByEveryone": true }]"""),
        )
    }

    @Test
    fun `a permission that is not on the spec's list cannot be held by everyone`() {
        assertProblem(
            "is held by everyone but is not on the list in spec/permissions.md",
            manifest(""""permissions": [{ "name": "Billing.Invoices.Read", "heldByEveryone": true }]"""),
        )
        // false is the default and is always allowed.
        ManifestReader.read(manifest(""""permissions": [{ "name": "Billing.Invoices.Read", "heldByEveryone": false }]"""), "test")
    }

    @Test
    fun `the catalog refuses a permission held by everyone that is not on the list or is a host permission`() {
        assertFailsWith<IllegalArgumentException> {
            PermissionCatalog(listOf(PermissionDefinition(PermissionName("Billing.Invoices.Read"), heldByEveryone = true)))
        }
        assertFailsWith<IllegalArgumentException> {
            PermissionCatalog(
                listOf(PermissionDefinition(PermissionName("Identity.People.Read"), PermissionScope.HOST, heldByEveryone = true)),
            )
        }
    }

    @Test
    fun `an operation that changes a boundTenant entity cannot use a permission held by everyone`() {
        fun json(
            method: String,
            tenancy: String,
        ) = identity(
            """"permissions": [{ "name": "Identity.People.Read", "heldByEveryone": true }],
            "entities": [{ "name": "Person", "tenancy": "$tenancy" }],
            "operations": [{ "operationId": "identityPeopleX", "method": "$method", "path": "/api/v1/user-lookup",
            "permission": "Identity.People.Read", "entity": "Person" }]""",
        )
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
            assertProblem(
                "changes boundTenant entity \"Person\" but its permission \"Identity.People.Read\" is held by everyone",
                json(method, "boundTenant"),
            )
        }
        // Reading a boundTenant entity is allowed, and so is changing a tenantScoped one (the rule is about bound tenants).
        ManifestReader.read(json("GET", "boundTenant"), "test")
        ManifestReader.read(json("POST", "tenantScoped"), "test")
    }

    @Test
    fun `permission parents are declared and acyclic`() {
        assertProblem(
            "undeclared parent \"Billing.Invoices.All\"",
            manifest(""""permissions": [{ "name": "Billing.Invoices.Read", "parent": "Billing.Invoices.All" }]"""),
        )
        val problems =
            problems(
                manifest(
                    """"permissions": [{ "name": "Billing.Invoices.A", "parent": "Billing.Invoices.B" },
                    { "name": "Billing.Invoices.B", "parent": "Billing.Invoices.A" },
                    { "name": "Billing.Invoices.C", "parent": "Billing.Invoices.A" }]""",
                ),
            )
        // Only the permissions on the cycle are reported, not C, which merely leads into it.
        assertEquals(2, problems.count { "cyclic" in it }, problems.toString())
    }

    @Test
    fun `operations name declared permissions, boolean features and entities of the same tenancy`() {
        val base =
            """"features": [{ "name": "Billing.Invoices.Seats", "valueType": "integer" }],
            "entities": [{ "name": "Rate", "tenancy": "none" }]"""

        fun op(extra: String) =
            manifest(
                """$base, "operations": [{ "operationId": "billingInvoicesList", "method": "GET", "path": "/api/v1/invoices",
                $extra }]""",
            )
        assertProblem("undeclared permission", op(""""permission": "Billing.Invoices.Read""""))
        assertProblem("undeclared feature", op(""""feature": "Billing.Invoices.Other""""))
        assertProblem("that is not boolean", op(""""feature": "Billing.Invoices.Seats""""))
        assertProblem("has a feature but is not tenantScoped", op(""""feature": "Billing.Invoices.Seats", "tenancy": "none""""))
        assertProblem("undeclared entity", op(""""entity": "Invoice""""))
        assertProblem("but its entity \"Rate\" has \"none\"", op(""""entity": "Rate""""))
    }

    @Test
    fun `agent tools name an operation and a risk that fits its method`() {
        fun tool(
            method: String,
            risk: String,
        ) = manifest(
            """"operations": [{ "operationId": "billingInvoicesX", "method": "$method", "path": "/api/v1/invoices" }],
            "agentTools": [{ "operation": "billingInvoicesX", "description": "x", "risk": "$risk", "requiresApproval": true }]""",
        )
        assertProblem("cannot have risk \"low\"", tool("POST", "low"))
        assertProblem("must have risk \"high\"", tool("DELETE", "medium"))
        ManifestReader.read(tool("DELETE", "high"), "test")
        assertProblem(
            "undeclared operation",
            manifest(""""agentTools": [{ "operation": "billingInvoicesY", "description": "y", "risk": "low" }]"""),
        )
    }

    @Test
    fun `auditReads is refused unless the host supports it`() {
        val json = manifest(""""entities": [{ "name": "Invoice", "auditReads": true }]""")
        assertProblem("sets auditReads", json)
        assertTrue(
            ManifestReader
                .read(json, "test", ManifestOptions(supportsAuditReads = true))
                .entities
                .single()
                .auditReads,
        )
    }

    @Test
    fun `recordAccess names two declared tenant permissions`() {
        fun json(
            read: String,
            write: String,
        ) = manifest(
            """"permissions": [{ "name": "Billing.Invoices.Read" }, { "name": "Billing.Invoices.ReadAll" },
               { "name": "Billing.Invoices.WriteAll" }, { "name": "Billing.Invoices.HostAll", "scope": "host" }],
               "entities": [{ "name": "Invoice", "recordAccess": { "rule": "department", "readAll": "$read", "writeAll": "$write" } }]""",
        )
        val access =
            ManifestReader
                .read(json("Billing.Invoices.ReadAll", "Billing.Invoices.WriteAll"), "test")
                .entities
                .single()
                .recordAccess
        assertEquals(ManifestRecordAccess.Rule.DEPARTMENT, access?.rule)
        assertEquals("Billing.Invoices.WriteAll", access?.writeAll)
        assertProblem("undeclared permission", json("Billing.Invoices.Nope", "Billing.Invoices.WriteAll"))
        assertProblem("must be a tenant permission", json("Billing.Invoices.ReadAll", "Billing.Invoices.HostAll"))
        assertProblem("two permissions", json("Billing.Invoices.ReadAll", "Billing.Invoices.ReadAll"))
    }

    @Test
    fun `events and ui name declared entities and permissions`() {
        assertProblem(
            "names undeclared entity \"Invoice\"",
            manifest(""""events": [{ "name": "sales.invoice.paid", "direction": "subscribes", "entity": "Invoice" }]"""),
        )
        assertProblem(
            "ui route \"/invoices\" names undeclared permission",
            manifest(""""ui": { "routes": [{ "path": "/invoices", "permission": "Billing.Invoices.Read" }] }"""),
        )
        assertProblem(
            "ui menu item \"invoices\" names undeclared permission",
            manifest(
                """"ui": { "menu": [{ "key": "invoices", "titleKey": "Billing.Invoices", "permission": "Billing.Invoices.Read" }] }""",
            ),
        )
    }

    @Test
    fun `a hand-built feature cannot have a decimal default`() {
        assertFailsWith<IllegalArgumentException> {
            ManifestFeature(
                "Billing.Invoices.Rate",
                com.eolentislabs.eolent.kernel.access.FeatureValueType.INTEGER,
                default = ManifestValue.Number("0.5".toBigDecimal()),
            )
        }
    }

    @Test
    fun `module names convert to PascalCase and camelCase`() {
        assertEquals("UserAdmin", ModuleNaming.pascal("user-admin"))
        assertEquals("Billing.Invoices", ModuleNaming.pascal("billing.invoices"))
        assertEquals("userAdmin", ModuleNaming.camel("user-admin"))
        assertEquals("userAdmin", ModuleNaming.camel("user.admin"))
        assertEquals("billingInvoices", ModuleNaming.camel("billing.invoices"))
    }

    @Test
    fun `the jobs example maps its job with the schema's defaults`() {
        val job = ManifestReader.read(example("jobs.module.json"), "jobs").jobs.single()
        assertEquals("Jobs.Runs.Prune", job.name)
        assertEquals(ManifestJob.Tenancy.HOST, job.tenancy)
        assertEquals(ManifestJob.Schedule("30 3 * * *", "UTC", null), job.schedule)
        assertEquals(ManifestJob.MissedRuns.RUN_ONCE, job.missedRuns)
    }

    private val jobPermissions =
        """"permissions": [
            { "name": "Billing.Invoices.Jobs", "displayName": "Jobs" },
            { "name": "Billing.Invoices.Jobs.Run", "displayName": "Run", "parent": "Billing.Invoices.Jobs" },
            { "name": "Billing.Invoices.Host", "displayName": "Host", "scope": "host" },
            { "name": "Billing.Invoices.Host.Run", "displayName": "Run", "parent": "Billing.Invoices.Host", "scope": "host" }
        ]"""

    @Test
    fun `a job maps every property`() {
        val job =
            ManifestReader
                .read(
                    manifest(
                        """$jobPermissions, "jobs": [{ "name": "Billing.Invoices.Rates.Load", "displayName": "Load", "tenancy": "perTenant",
                        "schedule": { "cron": "45 14 * * MON-FRI", "timeZone": "Europe/Prague", "calendar": "workingDays:CZ" },
                        "timeout": "PT5M", "retry": { "maxAttempts": 5, "backoff": "PT2M" }, "missedRuns": "skip",
                        "runPermission": "Billing.Invoices.Jobs.Run" }]""",
                    ),
                    "test.json",
                ).jobs
                .single()
        assertEquals(ManifestJob.Tenancy.PER_TENANT, job.tenancy)
        assertEquals(ManifestJob.Schedule("45 14 * * MON-FRI", "Europe/Prague", "workingDays:CZ"), job.schedule)
        assertEquals(java.time.Duration.ofMinutes(5), job.timeout)
        assertEquals(ManifestJob.Retry(5, java.time.Duration.ofMinutes(2)), job.retry)
        assertEquals(ManifestJob.MissedRuns.SKIP, job.missedRuns)
        assertEquals("Billing.Invoices.Jobs.Run", job.runPermission)
    }

    @Test
    fun `a queued job has no times of its own, is of a tenant and has a run permission`() {
        fun job(body: String) = manifest("""$jobPermissions, "jobs": [{ "name": "Billing.Invoices.Rates.Send", "queue": true, $body }]""")
        val allowed = """"tenancy": "perTenant", "runPermission": "Billing.Invoices.Jobs.Run""""
        assertEquals(
            true,
            ManifestReader
                .read(job(allowed), "test.json")
                .jobs
                .single()
                .queue,
        )
        assertProblem("must not declare \"schedule\"", job("""$allowed, "schedule": { "cron": "0 0 * * *" }"""))
        assertProblem("must not declare \"missedRuns\"", job("""$allowed, "missedRuns": "runOnce""""))
        assertProblem("its tenancy must be", job(""""tenancy": "host", "runPermission": "Billing.Invoices.Host.Run""""))
        assertProblem("must declare a \"runPermission\"", job(""""tenancy": "perTenant""""))
    }

    @Test
    fun `the job rules of spec jobs section 2 are enforced`() {
        fun job(body: String) = manifest("""$jobPermissions, "jobs": [{ "name": "Billing.Invoices.Rates.Load", $body }]""")
        assertProblem("must start with \"Billing.Invoices.\"", manifest(""""jobs": [{ "name": "Rates.Load", "tenancy": "host" }]"""))
        assertProblem(
            "duplicate job",
            manifest(
                """"jobs": [{ "name": "Billing.Invoices.A", "tenancy": "host" }, { "name": "Billing.Invoices.A", "tenancy": "host" }]""",
            ),
        )
        assertProblem("undeclared runPermission", job(""""tenancy": "host", "runPermission": "Billing.Invoices.Nope""""))
        assertProblem("must have scope \"host\"", job(""""tenancy": "host", "runPermission": "Billing.Invoices.Jobs.Run""""))
        assertProblem("must have scope \"tenant\"", job(""""tenancy": "perTenant", "runPermission": "Billing.Invoices.Host.Run""""))
        assertProblem("must have scope \"tenant\"", job(""""tenancy": "boundTenant", "runPermission": "Billing.Invoices.Host.Run""""))
        assertProblem(
            "not an IANA time zone",
            job(""""tenancy": "host", "schedule": { "cron": "0 0 * * *", "timeZone": "Mars/Olympus" }"""),
        )
        assertProblem(
            "reserved for the built-in calendars",
            job(""""tenancy": "host", "schedule": { "cron": "0 0 * * *", "calendar": "workingDays:SK" }"""),
        )
        assertProblem("uses \"L\"", job(""""tenancy": "host", "schedule": { "cron": "0 0 L * *" }"""))
        assertProblem("uses \"#\"", job(""""tenancy": "host", "schedule": { "cron": "0 0 * * 5#2" }"""))
        assertProblem("timeout of zero", job(""""tenancy": "host", "timeout": "PT0S""""))
        // Names of months and days are not the extensions they contain letters of.
        ManifestReader.read(
            job(""""tenancy": "host", "schedule": { "cron": "0 0 * JUL WED", "calendar": "company:prague" }"""),
            "test.json",
        )
    }
}
