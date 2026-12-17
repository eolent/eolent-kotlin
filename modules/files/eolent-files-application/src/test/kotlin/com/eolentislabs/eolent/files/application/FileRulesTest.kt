package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileRulesTest {
    @Test
    fun `a name loses its path and its control characters and keeps its letters`() {
        assertEquals("Příloha č. 1.txt", FileNames.clean("../../etc/Příloha č. 1.txt"))
        assertEquals("note.txt", FileNames.clean("C:\\temp\\note.txt"))
        assertEquals("ab.txt", FileNames.clean("  a\u0000b.txt "))
        assertEquals("", FileNames.clean("dir/"))
        assertEquals("", FileNames.clean(null))
    }

    @Test
    fun `the marks that reverse the direction of text are removed so exe-pdf cannot look like another type`() {
        assertEquals("invoicefdp.exe", FileNames.clean("invoice\u202Efdp.exe"))
        assertEquals("exe", FileNames.extension(FileNames.clean("invoice\u202Efdp.exe")))
    }

    @Test
    fun `half of a surrogate pair becomes the replacement character`() {
        assertEquals("a\uFFFDb.txt", FileNames.clean("a\uD800b.txt"))
    }

    @Test
    fun `an extension is lower case and without the dot`() {
        assertEquals("pdf", FileNames.extension("Contract.PDF"))
        assertEquals("", FileNames.extension("README"))
        assertEquals(listOf("pdf", "png", "txt"), FileTypes.parse(" PDF, .png ,,txt "))
    }

    @Test
    fun `the media type comes from the extension`() {
        assertEquals("application/pdf", FileTypes.mediaType("pdf"))
        assertEquals("application/octet-stream", FileTypes.mediaType("dwg"))
    }

    @Test
    fun `the first bytes of a picture or a pdf must be those of its type`() {
        assertTrue(FileTypes.matches("pdf", "%PDF-1.7".toByteArray()))
        assertFalse(FileTypes.matches("pdf", "<p>hello</p>".toByteArray()))
        assertTrue(
            FileTypes.matches(
                "png",
                byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 0),
            ),
        )
        assertTrue(FileTypes.matches("jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(FileTypes.matches("gif", "GIF89a".toByteArray()))
        assertTrue(FileTypes.matches("webp", "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1).copyOf(12)))
        assertFalse(FileTypes.matches("webp", "RIFF".toByteArray()))
        assertTrue(FileTypes.matches("txt", ByteArray(0)))
    }

    @Test
    fun `an upload stream counts, hashes and gives back the bytes it read ahead`() {
        val bytes = "%PDF-1.7 hello".toByteArray()
        UploadStream.start(ByteArrayInputStream(bytes), 100, FileTypes.HEADER_LENGTH).use {
            assertContentEquals(bytes.copyOf(FileTypes.HEADER_LENGTH), it.header)
            assertContentEquals(bytes, it.readAllBytes())
            assertEquals(bytes.size.toLong(), it.count)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { b -> "%02x".format(b) }, it.checksum())
        }
    }

    @Test
    fun `an upload stream stops at the first byte over the limit`() {
        val failure =
            assertFailsWith<PlatformException> {
                UploadStream.start(ByteArrayInputStream(ByteArray(11)), 10, FileTypes.HEADER_LENGTH).use { it.readAllBytes() }
            }
        assertEquals(PlatformErrors.PAYLOAD_TOO_LARGE.code, failure.type.code)
        UploadStream
            .start(
                ByteArrayInputStream(ByteArray(10)),
                10,
                FileTypes.HEADER_LENGTH,
            ).use { assertEquals(10, it.readAllBytes().size) }
    }

    @Test
    fun `an empty file has no header`() {
        UploadStream.start(ByteArrayInputStream(ByteArray(0)), 10, FileTypes.HEADER_LENGTH).use { assertEquals(0, it.header.size) }
    }

    @Test
    fun `a storage key is two parts of 32 hexadecimal characters and nothing else becomes a path`() {
        val key = StorageKeys.new(java.util.UUID.randomUUID())
        assertEquals(StorageKeys.LENGTH, key.length)
        val (tenant, name) = StorageKeys.split(key)
        assertEquals(key, StorageKeys.of(tenant, name))
        assertFailsWith<IllegalArgumentException> { StorageKeys.split("../../etc/passwd") }
        assertEquals(null, StorageKeys.of("..", name))
    }

    @Test
    fun `the keep time of removed content is at least seven days`() {
        assertFailsWith<IllegalArgumentException> { FilesOptions(keepRemoved = java.time.Duration.ofDays(6)) }
        assertEquals(java.time.Duration.ofDays(7), FilesOptions().keepRemoved)
    }
}
