package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.loading.LoadFileAdder
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

// The old files (hub spec/load.md section 11.2): added to the loaded records through the files module, with its rules.

internal class MappingFiles(
    val entity: String,
    val table: String,
    val from: String,
    val record: List<String>,
    val path: String,
    val name: String?,
    val folder: String,
)

internal class PlanFiles(
    val mapping: MappingFiles,
    /** The entry that loads the records. */
    val entry: PlanEntry,
    val read: LoadRead,
    val columns: Map<String, Int>,
) {
    val entity: String get() = entry.entity

    companion object {
        fun build(
            mapping: LoadMapping,
            entries: List<PlanEntry>,
            problems: MutableList<String>,
        ): List<PlanFiles> =
            mapping.files.mapNotNull { part ->
                val where = "files of ${part.entity} from ${part.from}"
                val before = problems.size
                val entry = entries.firstOrNull { it.entity == part.entity && it.mapping.name == part.table }
                if (entry == null) {
                    problems += "$where: no entry writes ${part.entity} with the name \"${part.table}\""
                    return@mapNotNull null
                }
                checkPrefix(mapping.source, part.from, where, problems)
                val table = LoadOneTable(mapping, part.from, where, "the files", problems)
                part.record.forEach(table::column)
                // Read in the order of the record and the path: the table needs no key of its own.
                table.column(part.path)
                val keyLength = table.size
                part.name?.let(table::column)
                if (problems.size != before) null else PlanFiles(part, entry, table.read(keyLength), table.columns)
            }

        /** Why the files cannot be added by this load program. */
        fun missing(
            adder: LoadFileAdder?,
            parts: List<PlanFiles>,
            mappingFolder: Path?,
        ): List<String> {
            if (parts.isEmpty()) return emptyList()
            if (adder == null) return listOf("the mapping has \"files\": the load program needs the files module")
            return parts.flatMap { part ->
                listOfNotNull(
                    "the records of ${part.entity} have no files: its module has to register a RecordWithFiles"
                        .takeUnless { adder.takes(part.entity) },
                    "there is no folder \"${part.mapping.folder}\" of the files of ${part.entity}"
                        .takeUnless { Files.isDirectory(LoadFolder.root(mappingFolder, part.mapping.folder)) },
                )
            }
        }
    }
}

/** Paths of the old files: nothing outside the folder of its part is read, whatever a row or a link says. */
internal object LoadFolder {
    fun root(
        mappingFolder: Path?,
        folder: String,
    ): Path =
        (mappingFolder ?: Path.of(""))
            .toAbsolutePath()
            .resolve(folder)
            .normalize()

    /** The file of [path]; null when it does not resolve inside [root]. */
    fun resolve(
        root: Path,
        path: String,
    ): Path? =
        try {
            // An old system on Windows wrote its paths with backslashes.
            val full = root.resolve(path.replace('\\', '/')).normalize()
            var existing = full
            while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent ?: break
            // Every link is followed; one that points nowhere or goes round fails here.
            val real = existing.toRealPath().resolve(existing.relativize(full)).normalize()
            val inside = root.toRealPath()
            real.takeIf { it != inside && it.startsWith(inside) }
        } catch (
            @Suppress("SwallowedException") unusable: InvalidPathException,
        ) {
            null
        } catch (
            @Suppress("SwallowedException") unusable: IOException,
        ) {
            null
        }
}

private const val BUFFER = 81_920
private const val SERVER_ERRORS = 500

private fun checksum(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { content ->
        val buffer = ByteArray(BUFFER)
        while (true) {
            val read = content.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

/** Adds the old files to the loaded records. */
internal class LoadAttach(
    private val run: LoadRun,
) {
    private val context = run.context

    fun attach(snapshot: LoadSnapshot): List<LoadFileResult> {
        val results =
            run.plan.files.map { part ->
                val result = LoadFileResult(part.entity, part.mapping.from)
                val root = LoadFolder.root(run.request.mappingFolder, part.mapping.folder)
                snapshot.read(part.read) { row ->
                    run.stopIfInterrupted()
                    result.read++
                    add(part, result, root, row)
                }
                result
            }
        count()
        return results
    }

    // One return for each thing that can be said of a row.
    @Suppress("ReturnCount")
    private fun add(
        part: PlanFiles,
        result: LoadFileResult,
        root: Path,
        row: List<Any?>,
    ) {
        val entity = part.entity

        fun at(column: String): Any? = row[part.columns.getValue(column)]
        val record: List<String>?
        val path: String?
        try {
            record = LoadValues.key(part.mapping.record.map(::at))
            path = LoadValues.key(listOf(at(part.mapping.path)))?.single()
        } catch (rejection: LoadRowException) {
            result.rejected++
            run.rejected += LoadRejection(entity, null, rejection.field, rejection.code)
            LOG.log(System.Logger.Level.WARNING) { "Load of the files of $entity: a row is rejected, ${rejection.code}" }
            return
        }
        if (path == null) {
            result.noFile++
            return
        }
        if (record == null) {
            result.notLoaded++
            return
        }
        val recordId = LegacyIds.of(run.request.mapping.source, part.mapping.table, record).value
        val key = LegacyIds.sha256(recordId)
        val map = context.unitOfWork.run { context.store.map(entity, listOf(key)) }[key]
        if (map == null) {
            if (context.unitOfWork.run { context.store.tombstones(entity, listOf(key)) }.isEmpty()) {
                result.notLoaded++
            } else {
                result.erased++
            }
            return
        }
        val state = run.records(part.entry, listOf(map.newId))[map.newId]
        if (state == null || state.deleted) {
            result.deleted++
            return
        }

        fun refuse() {
            result.refused++
            run.listed += LoadListed(entity, recordId, "refused-file")
        }
        val file = LoadFolder.resolve(root, path) ?: return refuse()
        if (!Files.isRegularFile(file)) {
            result.missing++
            run.listed += LoadListed(entity, recordId, "missing-file")
            return
        }
        try {
            // The same path with the same content on the same record, also one that a person removed since.
            val known = LegacyIds.sha256("${map.newId}\n$path\n${checksum(file)}")
            val carried = "file:$entity"
            if (context.unitOfWork.run { context.store.map(carried, listOf(known)) }.isNotEmpty()) {
                result.unchanged++
                return
            }
            val name =
                part.mapping.name
                    ?.let(::at)
                    .let { it as? String }
                    ?.takeIf { it.isNotBlank() }
                    ?: path.replace('\\', '/').substringAfterLast('/')
            val legacyId = "${run.request.mapping.source}:${part.mapping.from}:$known"
            // In a load scope, so the file has no audit entry and no event of its own.
            LoadScope.run { _ ->
                context.unitOfWork.run { outbox ->
                    Files.newInputStream(file).use { checkNotNull(context.files).add(entity, map.newId, name, it, outbox) }
                    context.store.insert(MapRow(carried, known, legacyId, null, map.newId, "", null, "file"))
                }
            }
            result.added++
        } catch (refused: EolentException) {
            if (refused.type.status >= SERVER_ERRORS) throw refused
            refuse()
        } catch (
            // A file that cannot be opened or read is refused like any other.
            @Suppress("SwallowedException") unreadable: IOException,
        ) {
            refuse()
        }
    }

    // The one entry of the files that loads added and no entry has counted: they have no entry of their own.
    private fun count() {
        val carried =
            run.plan.files
                .map { "file:${it.entity}" }
                .distinct()
        if (carried.isEmpty()) return
        context.unitOfWork.run { outbox ->
            val count = carried.sumOf(context.store::count)
            if (count > 0) context.audit?.recordLoad(outbox, "files", "StoredFile", count)
        }
    }
}
