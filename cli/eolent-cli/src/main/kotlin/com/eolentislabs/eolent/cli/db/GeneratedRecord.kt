package com.eolentislabs.eolent.cli.db

import tools.jackson.core.JacksonException
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest

/**
 * The hashes of one written file: of the text as the generator made it, and of the file as the command left it.
 * [written] is empty when the file is a person's: it is then never replaced or removed.
 */
internal data class GeneratedFile(
    val generated: String = "",
    val written: String = "",
)

/**
 * `import/<Module>.generated.json`: what `db import --generate` wrote, and from which report, so that a second run can
 * tell a file as it was written from one that a person changed, and can say what changed in the database since.
 * [report] is the text of the report.
 */
internal data class GeneratedRecord(
    val formatVersion: Int = 1,
    val report: String = "",
    val files: Map<String, GeneratedFile> = emptyMap(),
) {
    fun report(): ImportReport = ReportJson.read(report, "the record of what was generated")

    fun toJson(): String = mapper.writeValueAsString(copy(files = files.toSortedMap())).replace("\r\n", "\n") + "\n"

    companion object {
        private val mapper: JsonMapper =
            JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()

        fun path(module: String): String = "import/$module.generated.json"

        /** The hash of a text whatever its line endings are (a checkout may change them). */
        fun hash(text: String): String =
            "sha256:" +
                MessageDigest
                    .getInstance("SHA-256")
                    .digest(text.replace("\r\n", "\n").toByteArray())
                    .joinToString("") { "%02x".format(it) }

        @Suppress("SwallowedException") // The message says what is wrong with the file.
        fun parse(
            json: String,
            file: String,
        ): GeneratedRecord =
            try {
                val node = mapper.readTree(json)
                val files =
                    node.path("files").properties().associate { (name, value) ->
                        name to GeneratedFile(value.path("generated").asString(""), value.path("written").asString(""))
                    }
                if (node.path("formatVersion").asInt(0) != 1 || node.path("report").asString("").isEmpty()) {
                    throw ImportException("$file is not a record of this version of eolent")
                }
                GeneratedRecord(1, node.path("report").asString(), files)
            } catch (exception: JacksonException) {
                throw ImportException("$file cannot be read: ${exception.originalMessage}")
            }
    }
}
