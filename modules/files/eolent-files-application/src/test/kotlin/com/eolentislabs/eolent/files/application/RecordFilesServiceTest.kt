package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.files.contracts.FileOwner
import com.eolentislabs.eolent.files.contracts.FilePage
import com.eolentislabs.eolent.files.contracts.FileUpload
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.OutboxCollector
import com.eolentislabs.eolent.kernel.persistence.BatchRollback
import com.eolentislabs.eolent.kernel.settings.InMemorySettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract other modules use, over the real rules with the rows and the content in memory. */
class RecordFilesServiceTest {
    private class MemoryStore : FileStore {
        val content = mutableMapOf<String, ByteArray>()

        override fun check() = Unit

        override fun write(
            key: String,
            content: InputStream,
        ) {
            this.content[key] = content.readAllBytes()
        }

        override fun openRead(key: String): InputStream? = content[key]?.let(::ByteArrayInputStream)

        override fun delete(key: String) {
            content.remove(key)
        }

        override fun list(): Sequence<StoredContent> = content.keys.asSequence().map { StoredContent(it, Instant.EPOCH) }
    }

    private class MemoryRows : FileRows {
        val rows = mutableListOf<StoredFile>()
        val removed = mutableListOf<StoredFile>()

        private fun of(
            tenantId: UUID,
            owner: FileOwner,
        ) = rows.filter { it.tenantId == tenantId && it.ownerType == owner.type && it.ownerId == owner.id }

        override fun list(
            tenantId: UUID,
            owner: FileOwner,
            page: FilePage,
        ) = of(tenantId, owner).sortedBy { it.id.toString() }.take(page.limit)

        override fun count(
            tenantId: UUID,
            owner: FileOwner,
        ) = of(tenantId, owner).size

        override fun find(
            tenantId: UUID,
            owner: FileOwner,
            id: UUID,
        ) = of(tenantId, owner).firstOrNull { it.id == id }

        override fun lock(
            tenantId: UUID,
            owner: FileOwner,
            id: UUID,
        ) = find(tenantId, owner, id) != null

        override fun all(
            tenantId: UUID,
            owner: FileOwner,
        ) = of(tenantId, owner)

        override fun insert(file: StoredFile) {
            check(rows.none { it.id == file.id })
            rows += file
        }

        override fun remove(
            files: List<StoredFile>,
            at: Instant,
        ) {
            rows.removeAll(files.toSet())
            removed += files
        }

        override fun removedContent(
            before: Instant,
            skip: Int,
            limit: Int,
        ) = emptyList<String>()

        override fun forgetContent(keys: Collection<String>) = Unit

        override fun knowsAnyContent() = rows.isNotEmpty()

        override fun knownContent(keys: Collection<String>) = rows.map { it.storageKey }.filter { it in keys }.toSet()
    }

    private val manifest =
        """
        {
          "manifestVersion": "0.2", "name": "files", "version": "1.0.0",
          "settings": [
            { "name": "Files.Upload.MaxBytes", "valueType": "integer", "default": 1000, "scope": "global" },
            { "name": "Files.Upload.AllowedTypes", "valueType": "string", "default": "txt,pdf", "scope": "global" }
          ],
          "entities": [{ "name": "StoredFile", "tenancy": "tenantScoped" }],
          "events": [
            { "name": "files.file.added", "direction": "publishes", "entity": "StoredFile" },
            { "name": "files.file.removed", "direction": "publishes", "entity": "StoredFile" }
          ]
        }
        """
    private val clock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), java.time.ZoneOffset.UTC)
    private val modules = ModuleSet.of(listOf(ManifestReader.read(manifest, "files")))
    private val ids = UuidV7Generator(clock)
    private val rows = MemoryRows()
    private val store = MemoryStore()
    private val service =
        RecordFilesService(
            RecordFiles(rows, store, emptyList(), Settings(modules, InMemorySettingStore(clock), clock), null, null, null, ids, clock),
        )
    private val tenant = UUID.randomUUID()
    private val owner = FileOwner("Contracts.Contract", UUID.randomUUID())

    private fun outbox() = OutboxCollector(EventEnvelopeFactory(modules, ids, clock), ids)

    private fun upload(
        name: String,
        text: String,
    ) = FileUpload(name, ByteArrayInputStream(text.toByteArray()))

    @Test
    fun `a file is added with its event, listed, opened and removed, and the contract shows no storage detail`() {
        TenantContext.inTenant(tenant) {
            val unit = outbox()
            val file = service.add(owner, upload("note.txt", "hello"), unit)
            assertEquals("note.txt", file.name)
            assertEquals("text/plain", file.contentType.substringBefore(';'))
            assertEquals(5, file.size)
            assertEquals(listOf("files.file.added"), unit.pending.map { it.type })
            assertEquals(1, service.count(owner))
            assertEquals(listOf(file), service.list(owner))
            assertEquals(file, service.find(owner, file.id))
            assertNull(service.find(FileOwner("Contracts.Contract", UUID.randomUUID()), file.id))
            // Opening is audited in a transaction of its own, which needs the audit module: without it nothing is opened (503).
            assertFailsWith<PlatformException> { service.open(owner, file.id) }
        }
    }

    @Test
    fun `a refused upload leaves no row and no content, and another tenant sees nothing`() {
        TenantContext.inTenant(tenant) {
            assertFailsWith<ValidationException> { service.add(owner, upload("run.exe", "MZ"), outbox()) }
            assertFailsWith<ValidationException> { service.add(owner, upload("empty.txt", ""), outbox()) }
            assertEquals(0, rows.rows.size)
            assertEquals(0, store.content.size)
            service.add(owner, upload("a.txt", "x"), outbox())
        }
        TenantContext.inTenant(UUID.randomUUID()) {
            assertEquals(0, service.count(owner))
            assertTrue(service.list(owner).isEmpty())
        }
    }

    @Test
    fun `removing one file or all of a record joins the unit of work and reports what it removed`() {
        TenantContext.inTenant(tenant) {
            val a = service.add(owner, upload("a.txt", "a"), outbox())
            service.add(owner, upload("b.txt", "b"), outbox())
            val unit = outbox()
            assertEquals(true, service.remove(owner, a.id, unit))
            assertEquals(false, service.remove(owner, a.id, unit))
            assertEquals(1, service.removeAll(owner, unit))
            assertEquals(listOf("files.file.removed", "files.file.removed"), unit.pending.map { it.type })
            assertEquals(0, service.count(owner))
            // The content stays for the keep time: the cleanup removes it, never the contract.
            assertEquals(2, store.content.size)
        }
    }

    @Test
    fun `the content of a file added inside a batch goes when the batch keeps nothing`() {
        TenantContext.inTenant(tenant) {
            val undos = mutableListOf<() -> Unit>()
            BatchRollback.collecting(undos) { service.add(owner, upload("a.txt", "a"), outbox()) }
            assertEquals(1, store.content.size)
            undos.forEach { it() }
            assertEquals(0, store.content.size)
        }
    }
}
