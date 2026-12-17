package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileStore
import com.eolentislabs.eolent.files.application.FileStoreException
import com.eolentislabs.eolent.files.application.StorageKeys
import com.eolentislabs.eolent.files.application.StoredContent
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Content in a folder: `tenant/first two characters/name`, all from the key, which the module makes itself. Content is
 * written straight to its place: until the row of the file is committed nobody knows the key, so a half-written one is
 * only something for the cleanup. The backup scripts of an application know this layout.
 */
public class FolderFileStore(
    /** The folder, or null when none is configured: the store then refuses to be used. */
    public val root: Path?,
) : FileStore {
    private fun folder(): Path =
        root ?: throw IllegalStateException(
            "This application stores files, so it must be told where: set eolent.files.folder to a folder on a volume that is " +
                "backed up with the database. Without it the files would be inside the container and lost with it.",
        )

    override fun check() {
        val folder = folder()
        try {
            Files.createDirectories(folder)
            val probe = folder.resolve(".probe-" + UUID.randomUUID().toString().replace("-", ""))
            Files.write(probe, byteArrayOf(1))
            Files.delete(probe)
        } catch (exception: IOException) {
            throw IllegalStateException(
                "The folder of the files \"$folder\" (eolent.files.folder) cannot be written: ${exception.message}",
                exception,
            )
        }
    }

    @Suppress("ThrowsCount")
    override fun write(
        key: String,
        content: InputStream,
    ) {
        val path = pathOf(key)
        val out =
            try {
                Files.createDirectories(path.parent)
                Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } catch (exception: IOException) {
                throw failed("stored", exception)
            }
        out.use { stream ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                // The read is outside the guard: a client that goes away is not a failure of the store.
                val read = content.read(buffer)
                if (read < 0) break
                try {
                    stream.write(buffer, 0, read)
                } catch (exception: IOException) {
                    throw failed("stored", exception)
                }
            }
        }
        try {
            // On the disk before the row that names it is committed.
            java.nio.channels.FileChannel
                .open(path, StandardOpenOption.WRITE)
                .use { it.force(true) }
        } catch (exception: IOException) {
            throw failed("stored", exception)
        }
    }

    override fun openRead(key: String): InputStream? {
        val path = pathOf(key)
        return try {
            Files.newInputStream(path)
        } catch (_: NoSuchFileException) {
            null
        } catch (exception: IOException) {
            throw failed("opened", exception)
        }
    }

    override fun delete(key: String) {
        try {
            Files.deleteIfExists(pathOf(key))
        } catch (exception: IOException) {
            throw failed("removed", exception)
        }
    }

    override fun list(): Sequence<StoredContent> {
        val folder = folder()
        if (!Files.isDirectory(folder)) return emptySequence()
        return sequence {
            Files.walk(folder).use { paths ->
                for (path in paths) {
                    val relative = folder.relativize(path)
                    // Only what this class wrote: anything else in the folder is somebody else's and is never listed, so never cleaned up.
                    if (relative.nameCount != PARTS || !Files.isRegularFile(path)) continue
                    val tenant = relative.getName(0).toString()
                    val bucket = relative.getName(1).toString()
                    val name = relative.getName(2).toString()
                    val key = StorageKeys.of(tenant, name)
                    if (key != null &&
                        bucket == name.substring(0, 2)
                    ) {
                        yield(StoredContent(key, Files.getLastModifiedTime(path).toInstant()))
                    }
                }
            }
        }
    }

    private fun pathOf(key: String): Path {
        val (tenant, name) = StorageKeys.split(key)
        return folder().resolve(tenant).resolve(name.substring(0, 2)).resolve(name)
    }

    private fun failed(
        what: String,
        exception: IOException,
    ): FileStoreException =
        FileStoreException("Content could not be $what in the folder of the files.", exception).also {
            // A key that exists already is a bug, not an outage; the message stays the same for a client.
            if (exception is FileAlreadyExistsException) it.addSuppressed(exception)
        }

    private companion object {
        const val BUFFER = 81920
        const val PARTS = 3
    }
}
