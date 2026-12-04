package com.eolentislabs.eolent.cli.mcp

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * What the read tools refuse: a file outside the application, or one that is, or lies behind, a symbolic link (a link in
 * a cloned repository could lead anywhere on the machine).
 */
internal object Confinement {
    /** Whether [file] lies under [root] and neither it nor any folder between the root and it is a link. */
    fun noLinkBetween(
        root: Path,
        file: Path,
    ): Boolean {
        val top = root.toAbsolutePath().normalize()
        val target = file.toAbsolutePath().normalize()
        if (!target.startsWith(top) || target == top) return false
        var current: Path? = target
        while (current != null && current != top) {
            if (Files.isSymbolicLink(current)) return false
            current = current.parent
        }
        return true
    }

    /** The text of [file] when it is a regular file that [noLinkBetween] allows, else null. */
    fun readText(
        root: Path,
        file: Path,
    ): String? =
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && noLinkBetween(root, file) && Files.size(file) <= MAX_BYTES) {
            // A file that is not UTF-8, or cannot be read, is skipped like one that is not there.
            try {
                Files.readString(file)
            } catch (_: java.io.IOException) {
                null
            }
        } else {
            null
        }

    /** The largest file the tools read (a guide, a document, a manifest): a larger one is treated as absent. */
    const val MAX_BYTES = 1_000_000L
}
