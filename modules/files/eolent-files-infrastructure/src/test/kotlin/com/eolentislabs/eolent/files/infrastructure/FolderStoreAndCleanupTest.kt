package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.FilePage
import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileStoreException
import com.eolentislabs.eolent.files.application.FilesOptions
import com.eolentislabs.eolent.files.application.StorageKeys
import com.eolentislabs.eolent.files.application.StoredFile
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderStoreAndCleanupTest {
    private val folder: Path = Files.createTempDirectory("eolent-files-test")
    private val store = FolderFileStore(folder)
    private val tenant = UUID.randomUUID()

    @Test
    fun `content is written under tenant, two characters and name, and read back byte for byte`() {
        val key = StorageKeys.new(tenant)
        store.write(key, ByteArrayInputStream("hello".toByteArray()))
        val (t, name) = StorageKeys.split(key)
        assertTrue(Files.exists(folder.resolve(t).resolve(name.substring(0, 2)).resolve(name)))
        assertContentEquals("hello".toByteArray(), store.openRead(key)!!.use { it.readAllBytes() })
        store.delete(key)
        assertNull(store.openRead(key))
        store.delete(key)
    }

    @Test
    fun `a key is never overwritten`() {
        val key = StorageKeys.new(tenant)
        store.write(key, ByteArrayInputStream(byteArrayOf(1)))
        assertFailsWith<FileStoreException> { store.write(key, ByteArrayInputStream(byteArrayOf(2))) }
    }

    @Test
    fun `a key that is not of our making never becomes a path`() {
        assertFailsWith<IllegalArgumentException> { store.openRead("../../etc/passwd") }
    }

    @Test
    fun `the listing has only what this store wrote`() {
        val key = StorageKeys.new(tenant)
        store.write(key, ByteArrayInputStream(byteArrayOf(1)))
        folder.resolve("somebody-else").createDirectories()
        folder.resolve("somebody-else").resolve("notes.txt").writeText("not ours")
        assertEquals(listOf(key), store.list().map { it.key }.toList())
    }

    @Test
    fun `a store without a folder says what to do`() {
        val failure = assertFailsWith<IllegalStateException> { FolderFileStore(null).check() }
        assertTrue(failure.message!!.contains("eolent.files.folder"))
    }

    @Test
    fun `cleanup removes content of files removed long ago and of failed uploads, and keeps the rest`() {
        val now = Instant.parse("2026-12-17T10:00:00Z")
        val rows = Rows()
        val removedOld = StorageKeys.new(tenant)
        val removedNew = StorageKeys.new(tenant)
        val live = StorageKeys.new(tenant)
        val orphan = StorageKeys.new(tenant)
        listOf(removedOld, removedNew, live, orphan).forEach { store.write(it, ByteArrayInputStream(byteArrayOf(1))) }
        rows.removedAt[removedOld] = now.minusSeconds(8L * 86_400)
        rows.removedAt[removedNew] = now.minusSeconds(2L * 86_400)
        rows.removedAt[live] = null
        // The content of the failed upload is old, and no row knows it.
        old(orphan, now.minusSeconds(9L * 86_400))
        val cleanup = FileCleanup(rows, store, FilesOptions(), Clock.fixed(now, ZoneOffset.UTC))
        assertEquals(2, cleanup.run())
        assertNull(store.openRead(removedOld))
        assertNull(store.openRead(orphan))
        assertTrue(store.openRead(removedNew) != null)
        assertTrue(store.openRead(live) != null)
        assertTrue(removedOld !in rows.removedAt)
    }

    @Test
    fun `a store with content that the database does not know at all is left alone`() {
        val now = Instant.parse("2026-12-17T10:00:00Z")
        val key = StorageKeys.new(tenant)
        store.write(key, ByteArrayInputStream(byteArrayOf(1)))
        old(key, now.minusSeconds(30L * 86_400))
        assertEquals(0, FileCleanup(Rows(), store, FilesOptions(), Clock.fixed(now, ZoneOffset.UTC)).run())
        assertTrue(store.openRead(key) != null)
    }

    private fun old(
        key: String,
        at: Instant,
    ) {
        val (t, name) = StorageKeys.split(key)
        Files.setLastModifiedTime(
            folder.resolve(t).resolve(name.substring(0, 2)).resolve(name),
            java.nio.file.attribute.FileTime
                .from(at),
        )
    }

    // Only the content rows matter to the cleanup; the rest of the port is not used.
    private class Rows : FileRows {
        val removedAt = linkedMapOf<String, Instant?>()

        override fun removedContent(
            before: Instant,
            skip: Int,
            limit: Int,
        ) = removedAt.entries
            .filter { it.value != null && it.value!! < before }
            .sortedBy { it.value }
            .map { it.key }
            .drop(skip)
            .take(limit)

        override fun forgetContent(keys: Collection<String>) = keys.forEach { removedAt.remove(it) }

        override fun knowsAnyContent() = removedAt.isNotEmpty()

        override fun knownContent(keys: Collection<String>) = keys.filter { it in removedAt }.toSet()

        override fun list(
            tenantId: UUID,
            owner: FileOwner,
            page: FilePage,
        ): List<StoredFile> = error("not used")

        override fun count(
            tenantId: UUID,
            owner: FileOwner,
        ): Int = error("not used")

        override fun find(
            tenantId: UUID,
            owner: FileOwner,
            id: UUID,
        ): StoredFile? = error("not used")

        override fun lock(
            tenantId: UUID,
            owner: FileOwner,
            id: UUID,
        ): Boolean = error("not used")

        override fun all(
            tenantId: UUID,
            owner: FileOwner,
        ): List<StoredFile> = error("not used")

        override fun insert(file: StoredFile): Unit = error("not used")

        override fun remove(
            files: List<StoredFile>,
            at: Instant,
        ): Unit = error("not used")
    }
}
