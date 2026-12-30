package com.eolentislabs.eolent.load

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/** A file that holds personal data: only its owner can read it, and it is never seen half written. */
internal object LoadFiles {
    fun write(
        path: Path,
        text: String,
    ) {
        val temporary = path.resolveSibling("${path.fileName}.new")
        Files.deleteIfExists(temporary)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        Files.writeString(temporary, text)
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
