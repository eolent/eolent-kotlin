package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ReportStep
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * A second run of `--generate`: a file that is as it was written is replaced or removed, a new one is written, and a
 * person's file is left and named, with the difference to make by hand in `import/<Module>.patch`.
 */
internal class Update(
    private val root: Path,
    private val dryRun: Boolean,
    private val record: GeneratedRecord,
    private val steps: MutableList<ReportStep>,
) {
    private val next = linkedMapOf<String, GeneratedFile>()
    private val patch = StringBuilder()
    private var changes = 0

    /** [rendered]: what the report makes now; [old]: what the report of the last run made, where this version can make it. */
    fun run(
        rendered: Map<String, String>,
        old: Map<String, String>?,
    ) {
        (rendered.keys + record.files.keys).sorted().forEach { path ->
            val text = rendered[path]
            if (text == null) gone(path) else file(path, text, old?.get(path))
        }
        if (changes == 0) steps += ReportStep("edit", "the generated files", "skipped", "nothing that is generated changed")
        if (patch.isNotEmpty()) writePatch()
    }

    /** What the record keeps, once the command has made its own edits. */
    fun finish(): Map<String, GeneratedFile> =
        next.mapValues { (path, entry) ->
            val file = root.resolve(path)
            if (entry.written.isEmpty() || !file.exists()) entry else entry.copy(written = GeneratedRecord.hash(file.readText()))
        }

    private fun step(
        path: String,
        status: String,
        detail: String,
    ) {
        changes++
        steps += ReportStep("edit", path, status, detail)
    }

    private fun current(path: String): String? = root.resolve(path).takeIf { it.exists() }?.readText()

    private fun untouched(
        path: String,
        current: String?,
    ): Boolean = current != null && record.files[path]?.written == GeneratedRecord.hash(current)

    private fun write(
        path: String,
        text: String,
        detail: String,
    ) {
        if (!dryRun) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        step(path, if (dryRun) "planned" else "done", detail)
    }

    private fun gone(path: String) {
        val current = current(path) ?: return
        if (untouched(path, current)) {
            if (!dryRun) Files.delete(root.resolve(path))
            step(path, if (dryRun) "planned" else "done", "removed: it is no longer generated")
        } else {
            val why = "it is no longer generated, and it was changed after it was: remove it, or what it says of what is gone"
            step(path, BY_HAND, why)
        }
    }

    @Suppress("CyclomaticComplexMethod") // The cases of one file.
    private fun file(
        path: String,
        text: String,
        earlier: String?,
    ) {
        val current = current(path)
        val hash = GeneratedRecord.hash(text)
        val entry = record.files[path]
        val untouched = untouched(path, current)
        val same = entry != null && (entry.generated == hash || (earlier != null && GeneratedRecord.hash(earlier) == hash))
        next[path] = GeneratedFile(hash, if (untouched) entry!!.written else "")
        if (same) return
        val asWritten = untouched || (current != null && GeneratedRecord.hash(current) == hash)
        if (entry == null && current == null) {
            write(path, text, "new")
            next[path] = GeneratedFile(hash, hash)
        } else if (current == null) {
            // A file that a person removed stays removed, and no patch is made against what is not there.
            step(path, BY_HAND, "it was removed after it was generated, so it is not written again")
        } else if (asWritten) {
            if (GeneratedRecord.hash(current) != hash) {
                write(path, text, "as it was generated, so it is generated anew")
            }
            next[path] = GeneratedFile(hash, hash)
        } else {
            // The difference from what was generated before to what is generated now; where that text is not known, from
            // the file as it is.
            val exact = earlier != null && entry != null && GeneratedRecord.hash(earlier) == entry.generated
            patch.append(UnifiedDiff.of(path, if (exact) earlier else current, text))
            step(path, BY_HAND, "it was changed after it was generated: it is left as it is, make the difference of the patch by hand")
        }
    }

    // A patch that was not yet made by hand is not overwritten by the next.
    private fun writePatch() {
        val module = record.report().module
        var target = "import/$module.patch"
        var number = 2
        while (root.resolve(target).exists()) target = "import/$module.${number++}.patch"
        write(target, patch.toString(), "the differences to make by hand")
    }

    private companion object {
        const val BY_HAND = "by hand"
    }
}
