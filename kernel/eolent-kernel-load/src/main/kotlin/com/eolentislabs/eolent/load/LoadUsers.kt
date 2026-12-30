package com.eolentislabs.eolent.load

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The users of the tenant of a run, for the users file of a load (hub `spec/load.md` section 11.1). The load program
 * declares it as a bean over the identity module of the application. It only reads: a load creates no account and gives
 * nobody a permission.
 */
public interface LoadUserDirectory {
    /** The users of the current tenant with this e-mail address, compared without case. */
    public fun findByEmail(email: String): List<UUID>

    /** Whether the current tenant has the user. */
    public fun exists(userId: UUID): Boolean
}

/**
 * `users.csv`: the old users and who each of them is here. A person completes it, and what they wrote is kept. It holds
 * personal data, so only its owner can read it.
 */
internal object LoadUsers {
    private val HEADER = listOf("oldId", "signInName", "email", "active", "userId")

    private const val SIGN_IN_NAME = 1
    private const val EMAIL = 2
    private const val USER_ID = 4

    /** The user of each old user id, null for one that has none. Writes the file. */
    fun resolve(
        snapshot: LoadSnapshot,
        mapping: MappingUsers,
        secretColumns: List<String>,
        path: Path,
        directory: LoadUserDirectory,
    ): Map<String, UUID?> {
        val names = listOf(mapping.key, mapping.signInName, mapping.email, mapping.active)

        fun secret(column: String) = LoadPlan.isSecretName(column) || "${mapping.from}.$column" in secretColumns
        if (names.filterNotNull().any(::secret)) {
            throw LoadRefusedException("The \"users\" part of the mapping names a secret column, which is never read.")
        }
        val written = read(path)
        val columns = names.filterNotNull().map { LoadColumn(null, it) }
        val read = LoadRead(mapping.from, null, emptyList(), columns, 1, ::secret)
        val rows = mutableListOf<List<String>>()
        val users = LinkedHashMap<String, UUID?>()
        snapshot.read(read) { values ->
            var at = 0
            val texts =
                names.map { name ->
                    val value = if (name == null) null else values[at++].takeUnless { it == LoadBadValue }
                    Text.trim(value?.let(LegacyIds::text).orEmpty())
                }
            val oldId = LoadValues.key(values.take(1))?.single()
            if (oldId == null || oldId in users) return@read
            var userId =
                written
                    .remove(oldId)
                    ?.get(USER_ID)
                    ?.let(Text::trim)
                    .orEmpty()
            if (userId.isEmpty() && texts[EMAIL].isNotEmpty()) {
                directory.findByEmail(texts[EMAIL]).singleOrNull()?.let { userId = it.toString() }
            }
            // What a person wrote stays in the file as it is; it counts only when it is a user of this tenant.
            users[oldId] = LoadValues.uuid(userId)?.takeIf(directory::exists)
            rows += listOf(oldId, texts[SIGN_IN_NAME], texts[EMAIL], texts.last(), userId)
        }
        // Old users that are gone keep their line.
        rows += written.values
        write(path, rows)
        return users
    }

    private fun read(path: Path): LinkedHashMap<String, List<String>> {
        val lines = LinkedHashMap<String, List<String>>()
        if (!Files.exists(path)) return lines
        val records = LoadCsv.parse(Files.readString(path))
        if (records.firstOrNull() != HEADER) {
            throw LoadRefusedException("The users file does not begin with \"${HEADER.joinToString(",")}\"; it is left as it is.")
        }
        for (record in records.drop(1)) {
            if (record.size != HEADER.size || lines.put(record[0], record) != null) {
                throw LoadRefusedException(
                    "The users file has a line with another number of values, or two lines of one old user; it is left as it is.",
                )
            }
        }
        return lines
    }

    // Only its owner can read it, and it is never seen half written.
    private fun write(
        path: Path,
        rows: List<List<String>>,
    ) {
        val text = StringBuilder(LoadCsv.line(HEADER))
        for (row in rows) {
            // The id and the user are read back, so they stay as they are.
            text.append(
                LoadCsv.line(row.mapIndexed { column, value -> if (column in SIGN_IN_NAME..EMAIL) LoadCsv.guard(value) else value }),
            )
        }
        val temporary = path.resolveSibling("${path.fileName}.new")
        Files.deleteIfExists(temporary)
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        Files.writeString(temporary, text)
        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
