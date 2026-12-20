@file:Suppress("MagicNumber")

package com.eolentislabs.eolent.cli.hosting

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPOutputStream

/** The folder as a `.tar.gz`, how many files are in it, and what was left out with the reason. */
internal class PackedSource(
    val archive: ByteArray,
    val files: Int,
    val left: List<String>,
)

/**
 * Packs an application's folder for the Console. The same files give the same bytes on every run (sorted names, fixed
 * times, owner and group 0), so the Console can tell that it already has a source. What is not source stays out: version
 * control, build output, installed packages, environment files, keys, databases, logs, backups and large files.
 */
internal object SourcePacker {
    const val LARGE_FILE_BYTES: Long = 20L * 1024 * 1024

    // Tool folders and packages at any depth; `bin`, `obj` and backup folders only at the root (elsewhere they may be packages).
    private val skippedFolders = setOf(".git", "node_modules", ".gradle", ".kotlin", ".vs", ".idea")
    private val skippedAtRoot = setOf("bin", "obj", "backups", "key-backups")
    private val secretExtensions = listOf(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".sqlite", ".db", ".log", ".user")
    private val secretNames = setOf("id_rsa", "id_dsa", "id_ecdsa", "id_ed25519")

    // 2000-01-01 00:00:00 UTC.
    private const val FIXED_TIME = 946_684_800L

    fun pack(
        root: Path,
        includeLarge: Boolean,
    ): PackedSource {
        val files = mutableListOf<Pair<String, Path>>()
        val left = mutableListOf<String>()
        walk(root, "", includeLarge, files, left)
        files.sortWith { a, b -> a.first.compareTo(b.first) }
        val memory = ByteArrayOutputStream()
        GZIPOutputStream(memory).use { gzip ->
            files.forEach { (relative, full) -> entry(gzip, relative, full) }
            // Two empty blocks end an archive.
            gzip.write(ByteArray(BLOCK * 2))
        }
        return PackedSource(memory.toByteArray(), files.size, left)
    }

    /** Why a file is not packed, or null when it is. */
    fun reason(
        relativePath: String,
        length: Long,
        includeLarge: Boolean,
    ): String? {
        val name = relativePath.substringAfterLast('/')
        return when {
            name.startsWith("._") || name == ".DS_Store" -> "a Mac's hidden file"

            name.startsWith(".env", ignoreCase = true) &&
                !name.endsWith(".example", ignoreCase = true) &&
                !name.endsWith(".sample", ignoreCase = true) -> "an environment file (it may hold secrets)"

            name in secretNames -> "a private key"

            secretExtensions.any { name.endsWith(it, ignoreCase = true) } -> "a key, a database file, a log or a user file"

            !includeLarge && length > LARGE_FILE_BYTES -> "larger than ${LARGE_FILE_BYTES / (1024 * 1024)} MB (--include-large packs it)"

            else -> null
        }
    }

    private fun isNotSource(
        name: String,
        parent: String,
        path: String,
        folder: Path,
    ): Boolean =
        name in skippedFolders || (parent.isEmpty() && name in skippedAtRoot) || path == "web/dist" || isBuildOutput(name, parent, folder)

    // Gradle's output: `build` beside a Gradle build file (a package of that name is source), and IntelliJ's `out` at the root.
    private fun isBuildOutput(
        name: String,
        parent: String,
        folder: Path,
    ): Boolean =
        (
            name == "build" && (
                Files.exists(
                    folder.resolveSibling("build.gradle.kts"),
                ) || Files.exists(folder.resolveSibling("build.gradle"))
            )
        ) ||
            (name == "out" && parent.isEmpty())

    private fun walk(
        root: Path,
        relative: String,
        includeLarge: Boolean,
        files: MutableList<Pair<String, Path>>,
        left: MutableList<String>,
    ) {
        val folder = if (relative.isEmpty()) root else root.resolve(relative)
        val children = Files.list(folder).use { stream -> stream.toList().sortedBy { it.fileName.toString() } }
        for (child in children) {
            val name = child.fileName.toString()
            val path = if (relative.isEmpty()) name else "$relative/$name"
            when {
                Files.isSymbolicLink(child) -> {
                    left += "$path: a link"
                }

                Files.isDirectory(child) -> {
                    if (isNotSource(name, relative, path, child)) {
                        left += "$path/: not source (built, installed, a tool's folder or a backup)"
                    } else {
                        walk(root, path, includeLarge, files, left)
                    }
                }

                else -> {
                    val reason = reason(path, Files.size(child), includeLarge)
                    if (reason != null) left += "$path: $reason" else files += path to child
                }
            }
        }
    }

    private const val BLOCK = 512
    private const val NAME_FIELD = 100

    // A GNU tar entry: a name longer than 100 bytes goes in a preceding entry of type L (as GNU tar writes it).
    private fun entry(
        out: OutputStream,
        name: String,
        file: Path,
    ) {
        val bytes = Files.readAllBytes(file)
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        if (nameBytes.size >= NAME_FIELD) {
            val long = nameBytes + 0
            out.write(header("././@LongLink", 0b110_100_100, long.size.toLong(), 'L'))
            pad(out, long)
        }
        out.write(header(name, mode(file), bytes.size.toLong(), '0'))
        pad(out, bytes)
    }

    private fun mode(file: Path): Int =
        try {
            val permissions = Files.getPosixFilePermissions(file)
            PosixFilePermission.entries.foldIndexed(0) { index, bits, permission ->
                // OWNER_READ is the highest of the nine bits, OTHERS_EXECUTE the lowest.
                if (permission in permissions) bits or (1 shl (8 - index)) else bits
            }
        } catch (_: UnsupportedOperationException) {
            if (Files.isExecutable(file)) 0b111_101_101 else 0b110_100_100
        }

    private fun pad(
        out: OutputStream,
        content: ByteArray,
    ) {
        out.write(content)
        val rest = content.size % BLOCK
        if (rest != 0) out.write(ByteArray(BLOCK - rest))
    }

    private fun header(
        name: String,
        mode: Int,
        size: Long,
        type: Char,
    ): ByteArray {
        val block = ByteArray(BLOCK)

        fun put(
            offset: Int,
            width: Int,
            text: String,
        ) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            bytes.copyInto(block, offset, 0, minOf(bytes.size, width))
        }

        fun octal(
            offset: Int,
            width: Int,
            value: Long,
        ) = put(offset, width, value.toString(8).padStart(width - 1, '0'))

        put(0, NAME_FIELD, name)
        octal(100, 8, mode.toLong())
        octal(108, 8, 0)
        octal(116, 8, 0)
        octal(124, 12, size)
        octal(136, 12, FIXED_TIME)
        block[156] = type.code.toByte()
        put(257, 8, "ustar  ")
        // The checksum is the sum of every byte with its own field read as spaces.
        for (index in 148 until 156) block[index] = ' '.code.toByte()
        val sum = block.sumOf { it.toInt() and 0xff }
        put(148, 8, sum.toString(8).padStart(6, '0'))
        block[154] = 0
        block[155] = ' '.code.toByte()
        return block
    }
}
