package com.eolentislabs.eolent.load

import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import tools.jackson.core.JacksonException
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** The mapping file of an application (hub `spec/load.md` section 3): JSON that may hold comments, valid against the hub's schema. */
public class LoadMapping private constructor(
    /** The short name of the old system, the first part of every legacy identifier. */
    public val source: String,
    /** The IANA zone of old moments that carry none. */
    public val timeZone: String,
    internal val secretColumns: List<String>,
    internal val entries: List<MappingEntry>,
    internal val history: List<MappingHistory>,
    internal val files: List<MappingFiles>,
    internal val users: MappingUsers?,
    internal val series: List<MappingSeries>,
    internal val checks: List<MappingCheck>,
    internal val merge: List<MappingMerge>,
    /** The SHA-256 of the text of the mapping. */
    internal val fingerprint: String,
) {
    // One function for each part of the mapping.
    @Suppress("TooManyFunctions")
    public companion object {
        private val mapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build()

        private val schema: Schema by lazy {
            val stream =
                LoadMapping::class.java.getResourceAsStream("load-mapping.schema.json")
                    ?: error("The schema of the load mapping is missing from eolent-kernel-load.")
            stream.use { SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(it) }
        }

        /** Reads a mapping and checks it against the schema. */
        public fun parse(json: String): LoadMapping {
            val root =
                try {
                    mapper.readTree(json)
                } catch (
                    @Suppress("SwallowedException") invalid: JacksonException,
                ) {
                    // Only the line: the message of the parser can repeat the text.
                    throw LoadRefusedException(listOf("the mapping is not JSON (line ${invalid.location?.lineNr ?: 1})"))
                }
            val problems = schema.validate(root).map { "mapping ${it.instanceLocation}: ${it.message}" }.distinct()
            if (problems.isNotEmpty()) throw LoadRefusedException(problems)
            return LoadMapping(
                source = root.get("source").asString(),
                timeZone = root.get("timeZone").asString(),
                secretColumns = root.strings("secretColumns"),
                entries = root.items("entities").map(::entry),
                history = root.items("history").map(::history),
                files = root.items("files").map(::files),
                users = root.get("users")?.let(::users),
                checks = root.items("checks").map(::check),
                merge =
                    root.items("merge").map { rule ->
                        MappingMerge(
                            rule.get("entity").asString(),
                            rule.items("by").map { MappingMergeBy(it.get("field").asString(), it.text("compare")) },
                        )
                    },
                fingerprint = LegacyIds.sha256(json),
                series =
                    root.items("series").map { one ->
                        MappingSeries(
                            one.get("shape").asString(),
                            one.items("fields").map { it.get("entity").asString() to it.get("field").asString() },
                        )
                    },
            )
        }

        private fun history(node: JsonNode): MappingHistory {
            val kind = node.get("kind")
            return MappingHistory(
                entity = node.get("entity").asString(),
                table = node.get("table").asString(),
                from = node.get("from").asString(),
                key = node.strings("key"),
                record = node.strings("record"),
                at = node.get("at").asString(),
                user = node.text("user"),
                kindColumn = kind.get("column").asString(),
                kinds = kind.get("map").properties().associate { it.key to it.value.asString() },
                changes =
                    node.items("changes").map { change ->
                        MappingChange(
                            change.get("field").asString(),
                            change.text("old"),
                            change.text("new"),
                            change.items("when").map(::condition),
                            change.get("confirmed")?.booleanValue() ?: false,
                        )
                    },
            )
        }

        private fun files(node: JsonNode): MappingFiles =
            MappingFiles(
                entity = node.get("entity").asString(),
                table = node.get("table").asString(),
                from = node.get("from").asString(),
                record = node.strings("record"),
                path = node.get("path").asString(),
                name = node.text("name"),
                folder = node.get("folder").asString(),
            )

        private fun users(node: JsonNode): MappingUsers =
            MappingUsers(
                from = node.get("from").asString(),
                key = node.get("key").asString(),
                signInName = node.text("signInName"),
                email = node.get("email").asString(),
                active = node.text("active"),
            )

        private fun entry(node: JsonNode): MappingEntry =
            MappingEntry(
                target = node.get("target").asString(),
                from = node.get("from").asString(),
                alias = node.text("alias"),
                key = node.strings("key"),
                joins =
                    node
                        .items(
                            "join",
                        ).map { LoadJoin(it.get("table").asString(), it.get("column").asString(), it.get("equals").asString()) },
                query = node.text("query"),
                where =
                    node.items("where").map(::condition),
                fields =
                    node
                        .get("fields")
                        ?.properties()
                        ?.associate { it.key to rule(it.value) }
                        .orEmpty(),
                later = node.strings("later"),
            )

        private fun rule(node: JsonNode): MappingRule =
            MappingRule(
                column = node.text("column"),
                columns = node.get("columns")?.values()?.map { it.asString() },
                value = node.get("value")?.let(::scalar),
                sum = node.get("sum")?.values()?.map { it.asString() },
                join = node.get("join")?.values()?.map { it.asString() },
                separator = node.text("separator"),
                first = node.get("first")?.values()?.map { it.asString() },
                ref = node.text("ref"),
                table = node.text("table"),
                user = node.text("user"),
                map = node.get("map")?.properties()?.associate { it.key to scalar(it.value) },
                otherwise = node.get("else")?.let(::scalar),
                transform = node.text("transform"),
                default = node.get("default")?.let(::scalar),
                round = node.get("round")?.booleanValue() ?: false,
                keepEmpty = node.get("keepEmpty")?.booleanValue() ?: false,
            )

        private fun JsonNode.text(name: String): String? = get(name)?.asString()

        private fun JsonNode.items(name: String): List<JsonNode> = get(name)?.values()?.toList().orEmpty()

        private fun JsonNode.strings(name: String): List<String> = items(name).map { it.asString() }

        // A value of the mapping: a text, a truth value or a number.
        private fun condition(node: JsonNode): MappingCondition =
            MappingCondition(
                column = node.get("column").asString(),
                equalTo = node.get("equals")?.let(::scalar),
                among = node.get("in")?.values()?.map(::scalar),
                empty = node.get("empty")?.booleanValue(),
            )

        private fun check(node: JsonNode): MappingCheck {
            val target = node.get("target")
            return MappingCheck(
                id = node.get("id").asString(),
                kind = node.get("kind").asString(),
                table = node.get("table").asString(),
                columns = node.strings("columns"),
                by = node.text("by"),
                only = node.get("only")?.let(::condition),
                map = node.get("map")?.properties()?.associate { it.key to scalar(it.value) },
                entity = target.get("entity").asString(),
                field = target.text("field"),
                targetBy = target.text("by"),
                expected = node.text("expected"),
            )
        }

        private fun scalar(node: JsonNode): Any =
            when {
                node.isString -> node.asString()
                node.isBoolean -> node.booleanValue()
                else -> node.decimalValue()
            }
    }
}

internal class MappingEntry(
    val target: String,
    val from: String,
    val alias: String?,
    val key: List<String>,
    val joins: List<LoadJoin>,
    val query: String?,
    val where: List<MappingCondition>,
    val fields: Map<String, MappingRule>,
    val later: List<String>,
) {
    /** The name in legacy identifiers. */
    val name: String get() = alias ?: from
}

internal class MappingCondition(
    val column: String,
    val equalTo: Any?,
    val among: List<Any>?,
    val empty: Boolean?,
)

internal class MappingRule(
    val column: String?,
    val columns: List<String>?,
    val value: Any?,
    val sum: List<String>?,
    val join: List<String>?,
    val separator: String?,
    val first: List<String>?,
    val ref: String?,
    val table: String?,
    val user: String?,
    val map: Map<String, Any>?,
    val otherwise: Any?,
    val transform: String?,
    val default: Any?,
    val round: Boolean,
    val keepEmpty: Boolean,
) {
    companion object {
        /** The rule of a field that no entry maps: the old value as it is. */
        val NONE =
            MappingRule(null, null, null, null, null, null, null, null, null, null, null, null, null, null, false, false)
    }
}

internal class MappingUsers(
    val from: String,
    val key: String,
    val signInName: String?,
    val email: String,
    val active: String?,
)

internal class MappingSeries(
    val shape: String,
    /** Entity and field of each. */
    val fields: List<Pair<String, String>>,
)

// `expected` is a total measured earlier. It is information: the report shows it and no check judges it (section 12.2).
internal class MappingCheck(
    val id: String,
    val kind: String,
    val table: String,
    val columns: List<String>,
    val by: String?,
    val only: MappingCondition?,
    val map: Map<String, Any>?,
    val entity: String,
    val field: String?,
    val targetBy: String?,
    val expected: String?,
)

internal class MappingMerge(
    val entity: String,
    val by: List<MappingMergeBy>,
)

internal class MappingMergeBy(
    val field: String,
    val compare: String?,
)
