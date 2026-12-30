package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyRecord
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyResponse
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.localization.ModuleMessages
import com.eolentislabs.eolent.kernel.localization.ResourceFile
import com.eolentislabs.eolent.kernel.outbox.DeferredEvent
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.ProblemWriter
import com.eolentislabs.eolent.web.security.OperationRequirements
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What the hub's import category does not reach (the conformance host runs the rest): a link to an earlier row, the
 * cap of the errors, the request as a whole, and the key that a check ignores.
 */
class ImportEndpointsTest {
    private val folders = mutableMapOf<String, UUID>()
    private val cultures =
        object : DefaultCultures {
            override fun deploymentDefault() = "en"

            override fun tenantDefault(tenantId: UUID): String? = null
        }
    private var kept: Boolean? = null

    private val unitOfWork =
        object : UnitOfWork {
            override fun <T> run(work: (Outbox) -> T): T = work(NoOutbox)

            override fun <T> runSerializable(work: (Outbox) -> T): T = run(work)

            override fun <T> runRetryingConflicts(work: (Outbox) -> T): T = run(work)

            override fun <T> runBatch(
                keep: (T) -> Boolean,
                work: (UnitOfWorkBatch) -> T,
            ): T {
                val answer =
                    work(
                        object : UnitOfWorkBatch {
                            override fun <R> item(work: () -> R): R = work()
                        },
                    )
                kept = keep(answer)
                return answer
            }
        }

    private val folderMessages =
        ModuleMessages(
            "Files",
            "en",
            listOf(ResourceFile.read("""{ "Files.Folders.NameTaken.Detail": "Taken by {existingId}." }""", "en", "en.json")),
        )

    private val endpoints =
        ImportEndpoints(
            { unitOfWork },
            { null },
            MessageLocalizer(listOf(MessageLocalizer.platform(), folderMessages)),
            cultures,
            JsonMapper.builder().build(),
            maxRows = 2000,
        )

    private val action =
        ImportAction(
            module = "files",
            entity = "Folder",
            collectionPath = "/api/v1/folders",
            operationPrefix = "filesFolders",
            importPermission = "Files.Folders.Import",
            createPermission = "Files.Folders.Create",
            properties = setOf("name", "parentId"),
            required = setOf("name"),
            read = { row ->
                if (row["name"] !is String) throw ValidationException(listOf(item(PlatformErrors.Items.INVALID, "name")))
                row
            },
            validate = { row ->
                if (row["name"] == "held") {
                    val arguments = mapOf("existingId" to "f-1")
                    throw ValidationException(listOf(ValidationItem(ErrorCode("Files.Folders.NameTaken"), arguments = arguments)))
                }
                if (row["parentId"] == "gone") {
                    throw ValidationException(listOf(item(PlatformErrors.Items.UNKNOWN_VALUE, "parentId")))
                }
            },
            create = { row ->
                if (row["name"] == "taken") throw UniqueViolationException("uq_folder_name", tableName = "folder")
                UUID.randomUUID().also { folders[row.getValue("name") as String] = it }
            },
            key = ImportKey("name", of = { it["name"] }, find = { row -> folders[row["name"]] }),
            references =
                listOf(
                    ImportReference(
                        "parentId",
                        find = { names -> names.mapNotNull { name -> folders[name]?.let { ImportMatch(name, it) } } },
                        selfReference = true,
                    ),
                ),
        )

    private fun request(
        body: String,
        type: String = "application/json",
    ): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/folders/actions/import")
        request.contentType = type
        request.setContent(body.toByteArray())
        request.setAttribute(
            OperationRequirements::class.java.name,
            OperationRequirements(
                "filesFoldersImport",
                "files",
                Tenancy.TENANT_SCOPED,
                PermissionName("Files.Folders.Import"),
                null,
                authenticated = false,
                idempotent = true,
                alsoRequires = listOf(PermissionName("Files.Folders.Create")),
                dryRunUnkeyed = true,
            ),
        )
        return request
    }

    private fun import(body: String) = TenantContext.inTenant(UUID.randomUUID()) { endpoints.run(action, request(body)) }

    private fun problems(body: String) =
        assertFailsWith<ValidationException> { import(body) }.items.map {
            "${it.code.value} ${(it.location as? ProblemLocation.Pointer)?.pointer}"
        }

    @Test
    fun `a row may name the record of an earlier row, and only an import with no error is kept`() {
        val done = import("""{ "DryRun": false, "Rows": [ { "name": "a" }, { "Name": "b", "parent": " a " } ] }""")
        assertEquals(2, done.created)
        assertNull(done.wouldCreate)
        assertEquals(emptyList(), done.errors)
        assertEquals(true, kept)

        val wrong =
            import(
                """{ "dryRun": false, "rows": [ { "name": "c", "parent": "d" }, { "name": "d" }, {}, { "name": 1 }, { "name": null } ] }""",
            )
        assertEquals(
            listOf(
                "1 parent Eolent.Validation.UnknownValue",
                "3 name Eolent.Validation.Required",
                "4 name Eolent.Validation.Invalid",
                "5 name Eolent.Validation.Required",
            ),
            wrong.errors.map { "${it.row} ${it.field} ${it.code}" },
        )
        assertEquals("The value is not known.", wrong.errors.first().detail)
        assertEquals(0, wrong.created)
        assertEquals(false, kept)
    }

    // A rule of the database that no key of the import covers: the row is wrong, as it was before a create of one record
    // answered such a violation with 409 Eolent.Duplicate.
    @Test
    fun `a taken unique value is an error of its row, not a refused request`() {
        val answer = import("""{ "dryRun": false, "rows": [ { "name": "free" }, { "name": "taken" } ] }""")
        assertEquals(listOf("2 null Eolent.Validation.Duplicate"), answer.errors.map { "${it.row} ${it.field} ${it.code}" })
        assertEquals(0, answer.created)
        assertEquals(false, kept)
    }

    @Test
    fun `the detail of a row's error is formatted with the arguments of its item`() {
        val answer = import("""{ "dryRun": true, "rows": [ { "name": "held" } ] }""")
        assertEquals("Taken by f-1.", answer.errors.single().detail)
    }

    @Test
    fun `an error about a linked property is reported on the text the row used`() {
        folders["gone"] = UUID.randomUUID()
        val answer = import("""{ "dryRun": true, "rows": [ { "name": "x", "parentId": "gone" } ] }""")
        assertEquals("parentId", answer.errors.single().field)
    }

    @Test
    fun `a property given twice is one error on the last spelling, and a blank text names nothing`() {
        val answer =
            import(
                """
                { "dryRun": true, "rows": [
                    { "name": "a", "Name": "b" },
                    { "name": "c", "parent": "a", "parent": "b", "parent": "a" },
                    { "name": "d", "parent": "a", "Parent": "a" },
                    { "name": "e", "nothing": 1, "Nothing": 2 },
                    { "name": "f", "parent": "  " },
                    { "name": 1, "name": "g" },
                    { "other": 1, "name": "h", "Name": "h", "other": { "x": [1] } }
                ] }
                """,
            )
        assertEquals(
            listOf(
                "1 Name Eolent.Validation.Invalid",
                "2 parent Eolent.Validation.Invalid",
                "3 Parent Eolent.Validation.Invalid",
                "4 Nothing Eolent.Validation.Invalid",
                "6 name Eolent.Validation.Invalid",
                "7 other Eolent.Validation.Invalid",
                "7 Name Eolent.Validation.Invalid",
            ),
            answer.errors.map { "${it.row} ${it.field} ${it.code}" },
        )
        assertEquals(1, answer.wouldCreate)
    }

    @Test
    fun `the rows that count are those of the last rows property`() {
        val answer = import("""{ "dryRun": true, "rows": [ { "name": "a", "name": "a" } ], "rows": [ { "name": "b" } ] }""")
        assertEquals(emptyList(), answer.errors)
        assertEquals(1, answer.wouldCreate)
    }

    @Test
    fun `at most a thousand errors are answered, and the answer says so`() {
        val rows = List(1001) { "{}" }.joinToString()
        val answer = import("""{ "dryRun": true, "rows": [ $rows ] }""")
        assertEquals(1000, answer.errors.size)
        assertEquals(true, answer.errorsTruncated)
        assertEquals(0, answer.wouldCreate)
    }

    @Test
    fun `what is wrong with the request as a whole is a validation problem`() {
        assertEquals(listOf("Eolent.Validation.Malformed null"), problems("[]"))
        assertEquals(listOf("Eolent.Validation.Malformed null"), problems("{"))
        assertEquals(listOf("Eolent.Validation.Required /dryRun", "Eolent.Validation.Required /rows"), problems("{}"))
        assertEquals(
            listOf("Eolent.Validation.Invalid /dryRun", "Eolent.Validation.Invalid /rows"),
            problems("""{ "dryRun": "no", "rows": {} }"""),
        )
        assertEquals(listOf("Eolent.Validation.Required /rows"), problems("""{ "dryRun": true, "rows": [] }"""))
        assertEquals(listOf("Eolent.Validation.Invalid /rows/1"), problems("""{ "dryRun": true, "rows": [ {}, 2 ] }"""))
        val over = List(2001) { "{}" }.joinToString()
        assertEquals(listOf("Eolent.Validation.OutOfRange /rows"), problems("""{ "dryRun": true, "rows": [ $over ] }"""))
        val refused =
            assertFailsWith<PlatformException> {
                TenantContext.inTenant(UUID.randomUUID()) { endpoints.run(action, request("{}", "text/plain")) }
            }
        assertEquals(415, refused.type.status)
    }

    @Test
    fun `a check ignores its idempotency key, and a create does not`() {
        val claimed = mutableListOf<String>()
        val store =
            object : IdempotencyStore {
                override fun find(
                    subject: String,
                    key: String,
                ): IdempotencyRecord? = null

                override fun claim(
                    subject: String,
                    key: String,
                    requestHash: String,
                ) {
                    claimed += key
                }

                override fun complete(
                    subject: String,
                    key: String,
                    response: IdempotencyResponse,
                ) = true

                override fun release(
                    subject: String,
                    key: String,
                ) = Unit
            }
        val filter =
            IdempotencyFilter(
                { store },
                ProblemWriter(MessageLocalizer(listOf(MessageLocalizer.platform())), cultures),
            )
        val tenant = UUID.randomUUID()

        fun send(
            body: String,
            key: String,
        ): String? {
            val request = request(body)
            request.addHeader(IdempotencyFilter.HEADER, key)
            val chain = MockFilterChain()
            TenantContext.run(tenant, Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)) {
                filter.doFilter(request, MockHttpServletResponse(), chain)
            }
            return chain.request
                ?.inputStream
                ?.readAllBytes()
                ?.decodeToString()
        }
        val check = """{ "dryRun": true, "rows": [] }"""
        // Not even a key that is no key.
        assertEquals(check, send(check, "not a key"))
        assertEquals(emptyList(), claimed)
        val create = """{ "dryRun": false, "rows": [] }"""
        assertNotNull(send(create, "k-1"))
        assertEquals(listOf("k-1"), claimed)
    }

    // Nothing here publishes an event.
    private object NoOutbox : Outbox {
        override val pending = emptyList<EventEnvelope>()
        override val deferred = emptyList<DeferredEvent>()

        override fun add(envelope: EventEnvelope) = error("unused")

        override fun publish(
            type: String,
            data: Any,
            subject: String?,
        ) = error("unused")

        override fun publishAfterNumbering(
            type: String,
            subject: String?,
            data: () -> Any,
        ) = error("unused")

        override fun clear() = Unit
    }

    private companion object {
        fun item(
            code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
            name: String,
        ) = ValidationItem(code, ProblemLocation.Pointer("/$name"))
    }
}
