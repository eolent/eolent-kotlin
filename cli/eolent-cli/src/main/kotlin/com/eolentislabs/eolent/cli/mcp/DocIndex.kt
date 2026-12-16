package com.eolentislabs.eolent.cli.mcp

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ln

/**
 * The documents the server can search and read: the guides of the application (AGENTS.md, llms.txt and the files it
 * links, README.md), the README of each installed package of the web kit (the @eolent scope) in its web project, and the
 * documents packed in
 * this jar (`eolent-docs/...`). Markdown and text only, by sections; search ranks them with BM25, the heading above the body.
 */
internal class DocIndex(
    appRoot: Path?,
    packed: Map<String, String> = packedOnce,
) {
    private val documents = linkedMapOf<String, String>()
    private val sections = mutableListOf<Section>()
    private val frequency = mutableMapOf<String, Int>()
    private val hasPacked = packed.isNotEmpty()
    private val average: Double

    private class Section(
        val path: String,
        val heading: String,
        val body: String,
        val terms: Map<String, Int>,
        val length: Int,
    )

    init {
        if (appRoot != null) {
            walk(appRoot, appRoot).filter { it.fileName.toString().lowercase() in GUIDES }.forEach { file ->
                add(appRoot.relativize(file).toString().replace('\\', '/'), file, appRoot)
                if (file.fileName.toString().equals("llms.txt", ignoreCase = true)) {
                    linked(file, appRoot).forEach { add(appRoot.relativize(it).toString().replace('\\', '/'), it, appRoot) }
                }
            }
            kit(appRoot)
        }
        packed.forEach { (path, text) ->
            if (path.endsWith(SCHEMA_SUFFIX)) addSchema(path, text) else addText("eolent-docs/$path", text)
        }
        sections.forEach { section -> section.terms.keys.forEach { frequency.merge(it, 1, Int::plus) } }
        average = if (sections.isEmpty()) 1.0 else sections.map { it.length }.average()
    }

    /** Ranked sections for the words of [query], at most [limit], with a snippet each. */
    fun search(
        query: String,
        limit: Int,
    ): ObjectNode {
        val terms =
            WORD
                .findAll(query)
                .map { it.value.lowercase() }
                .distinct()
                .toList()
        val scored =
            sections
                .map { it to score(it, terms) }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<Section, Double>> { it.second }.thenBy { it.first.path })
                .take(limit)
        val answer = nodes.objectNode()
        val results = answer.putArray("results")
        scored.forEach { (section, _) ->
            results
                .addObject()
                .put("path", section.path)
                .put("heading", section.heading)
                .put("snippet", snippet(section.body, terms))
        }
        if (!hasPacked) answer.put("note", "This build has no packed Eolent documents; only the documents of the application are searched.")
        return answer
    }

    /** The whole document at [path], or its section under [heading]; null when the index has neither. */
    fun read(
        path: String,
        heading: String?,
    ): String? {
        val text = documents[path] ?: return null
        if (heading == null) return text
        return sections.firstOrNull { it.path == path && it.heading == heading }?.let { "${it.heading}\n\n${it.body}" }
    }

    private fun score(
        section: Section,
        terms: List<String>,
    ): Double =
        terms.sumOf { term ->
            val tf = section.terms[term] ?: return@sumOf 0.0
            val df = frequency[term] ?: 0
            val idf = ln(1 + (sections.size - df + HALF) / (df + HALF))
            idf * (tf * (K1 + 1)) / (tf + K1 * (1 - B + B * section.length / average))
        }

    private fun snippet(
        body: String,
        terms: List<String>,
    ): String {
        // On the body itself: lowercase() can change a text's length (İ becomes two characters), so an offset in a
        // lowercased copy may not fit the body.
        val at = terms.mapNotNull { term -> body.indexOf(term, ignoreCase = true).takeIf { it >= 0 } }.minOrNull() ?: 0
        val start = maxOf(0, at - SNIPPET_BEFORE)
        return body.substring(start, minOf(body.length, start + SNIPPET_LENGTH)).replace(Regex("\\s+"), " ").trim()
    }

    // The web kit's packages installed in a web project of the application (web/node_modules/@eolent/<package>): the
    // README of each is the kit's API reference, indexed as eolent-docs/kit/<package>.md.
    private fun kit(appRoot: Path) {
        val projects =
            listOf(appRoot) +
                Files.list(appRoot).use { s ->
                    s.toList().filter { Files.isDirectory(it) && !Files.isSymbolicLink(it) && it.fileName.toString() !in SKIPPED }.sorted()
                }
        for (project in projects) {
            val scope = project.resolve("node_modules/@eolent")
            if (!Files.isDirectory(scope) || !Confinement.noLinkBetween(appRoot, scope)) continue
            Files.list(scope).use { it.toList() }.sorted().forEach { pkg ->
                val readme = pkg.resolve("README.md")
                Confinement.readText(appRoot, readme)?.let { addText("eolent-docs/kit/${pkg.fileName}.md", it) }
            }
        }
    }

    private fun add(
        path: String,
        file: Path,
        appRoot: Path,
    ) {
        if (path in documents) return
        Confinement.readText(appRoot, file)?.let { addText(path, it) }
    }

    private fun addText(
        path: String,
        text: String,
    ) {
        if (path in documents) return
        documents[path] = text
        var heading = path.substringAfterLast('/')
        val body = mutableListOf<String>()

        fun flush() {
            val joined = body.joinToString("\n").trim()
            val terms = mutableMapOf<String, Int>()
            WORD.findAll(joined).forEach { terms.merge(it.value.lowercase(), 1, Int::plus) }
            // The heading counts three times: a section about a thing outranks one that mentions it.
            WORD.findAll(heading).forEach { terms.merge(it.value.lowercase(), HEADING_WEIGHT, Int::plus) }
            sections += Section(path, heading, joined, terms, maxOf(1, terms.values.sum()))
            body.clear()
        }
        // A line that starts with # inside a fenced code block is code (a shell comment), not a heading.
        var fence: String? = null
        for (line in text.replace("\r\n", "\n").split('\n')) {
            // As CommonMark: the block closes on a line of the opening character alone, at least as long as the opening.
            val marker = FENCE.find(line.trimStart())?.value
            val open = fence
            if (open == null) {
                fence = marker
            } else if (closes(open, line.trim())) {
                fence = null
            }
            if (fence == null && line.startsWith('#') && line.trimStart('#').startsWith(' ')) {
                flush()
                heading = line.trimStart('#').trim()
            } else {
                body += line
            }
        }
        flush()
    }

    // A JSON schema as Markdown: its description, the top-level properties, then a section per definition with its
    // properties and its JSON, so that search_docs finds "valueType" or "arguments" in the section of the definition and
    // read_doc returns the exact rules. Indexed as eolent-docs/<folder>/<name>.md. A schema that cannot be read is left out.
    private fun addSchema(
        path: String,
        text: String,
    ) {
        val schema = runCatching { JSON.readTree(text) }.getOrNull() as? ObjectNode ?: return
        val name = path.substringAfterLast('/')
        val title = schema.path("title").stringValue(null) ?: "JSON schema"
        val out = StringBuilder()
        out
            .append("# ")
            .append(title)
            .append(" (")
            .append(name)
            .append(")\n\n")
        schema.path("description").stringValue(null)?.let { out.append(it).append("\n\n") }
        out.append(
            "The JSON schema that this version checks the file against; each definition below has a section of its own with its JSON.\n\n",
        )
        out
            .append("## ")
            .append(title)
            .append(": top-level properties (")
            .append(name)
            .append(")\n\n")
        properties(out, schema)
        val definitions = schema.path("\$defs") as? ObjectNode
        for (definition in definitions?.propertyNames()?.sorted().orEmpty()) {
            val body = definitions!!.get(definition) as? ObjectNode ?: continue
            out
                .append(
                    "## ",
                ).append(title)
                .append(": ")
                .append(definition)
                .append(" (")
                .append(name)
                .append(" \$defs/")
                .append(definition)
                .append(")\n\n")
            body.path("description").stringValue(null)?.let { out.append(it).append("\n\n") }
            val holders =
                (schema.path("properties") as? ObjectNode)
                    ?.properties()
                    ?.filter { (_, rule) ->
                        (rule.path("\$ref").stringValue(null) ?: rule.path("items").path("\$ref").stringValue(null)) ==
                            "#/\$defs/$definition"
                    }?.map { "`${it.key}`" }
                    .orEmpty()
            if (holders.isNotEmpty()) out.append("The top-level property ").append(holders.joinToString()).append(" holds it.\n\n")
            properties(out, body)
            out.append("```json\n").append(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(body)).append("\n```\n\n")
        }
        addText("eolent-docs/" + path.removeSuffix(".json") + ".md", out.toString())
    }

    private fun properties(
        out: StringBuilder,
        owner: ObjectNode,
    ) {
        val properties = owner.path("properties") as? ObjectNode ?: return
        val required = owner.path("required").mapNotNull { it.stringValue(null) }.toSet()
        for ((property, rule) in properties.properties()) {
            if (rule !is ObjectNode) continue
            out
                .append("- `")
                .append(property)
                .append("` (")
                .append(kind(rule))
                .append(
                    if (property in
                        required
                    ) {
                        ", required"
                    } else {
                        ""
                    },
                ).append(')')
            rule.path("description").stringValue(null)?.let { out.append(": ").append(it) }
            out.append('\n')
        }
        out.append('\n')
    }

    private fun kind(rule: JsonNode): String {
        val values = rule.path("enum")
        if (values.isArray) return "one of " + values.joinToString { it.toString() }
        rule.path("\$ref").stringValue(null)?.let { return "see " + it.substringAfterLast('/') }
        val type = rule.path("type")
        val text = if (type.isArray) type.joinToString(" or ") { it.asString() } else type.stringValue(null) ?: "any"
        return if (text == "array" && rule.path("items").isObject) "array of " + kind(rule.path("items")) else text
    }

    // A closing fence: only the opening's character, at least as many as it has.
    private fun closes(
        open: String,
        line: String,
    ): Boolean = line.length >= open.length && line.all { it == open[0] }

    companion object {
        private val nodes = JsonNodeFactory.instance

        // The packed documents never change while the server runs; the application's are read again on every search,
        // as a client edits them between calls.
        private val packedOnce by lazy { packedDocuments() }
        private val FENCE = Regex("^(```+|~~~+)")
        private val JSON = JsonMapper.builder().build()
        private const val SCHEMA_SUFFIX = ".schema.json"
        private val WORD = Regex("""[\p{L}\p{Nd}]+""")
        private val LINK = Regex("""]\(([^)#\s]+)(?:#[^)]*)?\)""")
        private val GUIDES = setOf("agents.md", "llms.txt", "readme.md")
        private val SKIPPED = setOf("build", ".gradle", "node_modules", ".git", ".idea", "out", "bin", ".kotlin")
        private val ALLOWED = setOf("md", "txt")
        private const val K1 = 1.4
        private const val B = 0.75
        private const val HALF = 0.5
        private const val HEADING_WEIGHT = 3
        private const val SNIPPET_BEFORE = 60
        private const val SNIPPET_LENGTH = 240

        /** The documents packed in this jar under META-INF/eolent/docs (listed in its index.txt, as a jar cannot be listed). */
        fun packedDocuments(): Map<String, String> {
            val loader = DocIndex::class.java.classLoader
            val index = loader.getResourceAsStream("META-INF/eolent/docs/index.txt")?.use { String(it.readAllBytes()) } ?: return emptyMap()
            return index.lines().filter { it.isNotBlank() }.associateWith { path ->
                loader.getResourceAsStream("META-INF/eolent/docs/$path")!!.use { String(it.readAllBytes(), Charsets.UTF_8) }
            }
        }

        private fun walk(
            folder: Path,
            appRoot: Path,
        ): List<Path> =
            Files.list(folder).use { it.toList() }.sorted().flatMap { entry ->
                when {
                    Files.isSymbolicLink(entry) -> emptyList()

                    Files.isDirectory(entry) -> if (entry.fileName.toString() in SKIPPED) emptyList() else walk(entry, appRoot)

                    entry.fileName
                        .toString()
                        .substringAfterLast('.', "")
                        .lowercase() in ALLOWED -> listOf(entry)

                    else -> emptyList()
                }
            }

        // A link in an llms.txt is followed only to a .md or .txt file inside the application.
        private fun linked(
            llms: Path,
            appRoot: Path,
        ): List<Path> =
            LINK
                .findAll(Confinement.readText(appRoot, llms).orEmpty())
                .map { it.groupValues[1] }
                .filter { !it.contains("://") }
                .map { llms.parent.resolve(it).normalize() }
                .filter {
                    it.fileName
                        .toString()
                        .substringAfterLast('.', "")
                        .lowercase() in ALLOWED
                }.filter { Files.isRegularFile(it) && Confinement.noLinkBetween(appRoot, it) }
                .toList()
    }
}
