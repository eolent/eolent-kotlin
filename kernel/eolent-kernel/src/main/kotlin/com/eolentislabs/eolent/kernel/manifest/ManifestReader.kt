package com.eolentislabs.eolent.kernel.manifest

import com.eolentislabs.eolent.kernel.access.FeatureValueType
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.InputStream
import java.time.DateTimeException
import java.time.Duration

/** What the host supports, which decides which manifests it must refuse. */
public data class ManifestOptions(
    /**
     * Whether the host records successful reads of entities that set `auditReads` (`spec/audit.md`). False until the
     * audit module supports it; a manifest that sets it is then refused.
     */
    val supportsAuditReads: Boolean = false,
) {
    public companion object {
        /** The manifest format this kernel reads. */
        public const val SUPPORTED_MANIFEST_VERSION: String = "0.2"
    }
}

/** A manifest that cannot be loaded, with every problem found, so all of them are fixed in one run. */
public class ManifestException(
    /** Names the manifest: a file, a resource or a module. */
    public val source: String,
    problems: List<String>,
    cause: Throwable? = null,
) : RuntimeException("$source: the module manifest is not valid:\n" + problems.joinToString("\n") { "  - $it" }, cause) {
    public val problems: List<String> = problems.toList()

    init {
        require(problems.isNotEmpty()) { "A manifest error names at least one problem." }
    }
}

/**
 * Reads a module manifest and checks it: first against the hub's `spec/module.schema.json` (a copy at the commit in
 * `hub-ref.txt`, compared with the hub in CI), then against the rules the schema cannot express. A manifest that fails
 * is never returned: [ManifestException] lists every problem.
 */
public object ManifestReader {
    private const val SCHEMA_RESOURCE = "module.schema.json"

    // A key written twice is an error, not "the last one wins", so a manifest cannot hide a value from a reviewer.
    private val mapper: JsonMapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

    private val schema: Schema by lazy {
        val stream =
            ManifestReader::class.java.getResourceAsStream(SCHEMA_RESOURCE)
                ?: error("The manifest schema $SCHEMA_RESOURCE is missing from the kernel.")
        stream.use { SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(it) }
    }

    /** Reads and checks the manifest in [json]; [source] names it in error messages. */
    public fun read(
        json: String,
        source: String,
        options: ManifestOptions = ManifestOptions(),
    ): ModuleManifest {
        require(source.isNotBlank()) { "Name the manifest's source." }
        val node = parse(json, source)
        val schemaProblems =
            schema
                .validate(
                    node,
                ).map { "${it.instanceLocation.toString().ifEmpty { "(root)" }}: ${it.message}" }
                .distinct()
        if (schemaProblems.isNotEmpty()) throw ManifestException(source, schemaProblems)
        val mapping = mutableListOf<String>()
        val manifest = ManifestMapping(mapping).manifest(node)
        val problems = mapping + ManifestChecks.check(manifest, options)
        if (problems.isNotEmpty()) throw ManifestException("$source (module \"${manifest.name}\")", problems)
        return manifest
    }

    private fun parse(
        json: String,
        source: String,
    ): JsonNode =
        try {
            mapper.readTree(json)
        } catch (exception: JacksonException) {
            throw ManifestException(source, listOf("not valid JSON: ${exception.originalMessage}"), exception)
        }

    /** Reads and checks the manifest in [stream] (UTF-8), which this closes. */
    public fun read(
        stream: InputStream,
        source: String,
        options: ManifestOptions = ManifestOptions(),
    ): ModuleManifest = read(stream.use { String(it.readAllBytes(), Charsets.UTF_8) }, source, options)
}

/**
 * Builds the model from a tree that the schema accepted, so each property already has its type. What the schema
 * allows but the model cannot hold (an integer beyond a Long) goes to [problems].
 */
private class ManifestMapping(
    private val problems: MutableList<String>,
) {
    fun manifest(node: JsonNode): ModuleManifest =
        ModuleManifest(
            manifestVersion = node.text("manifestVersion"),
            name = node.text("name"),
            version = version(node.text("version")),
            displayName = node.textOrNull("displayName"),
            description = node.textOrNull("description"),
            dependencies =
                node.list("dependencies") {
                    ManifestDependency(it.text("name"), it.textOrNull("versionRange"), it.get("optional")?.booleanValue() ?: false)
                },
            permissions = node.list("permissions", ::permission),
            features = node.list("features", ::feature),
            settings = node.list("settings", ::setting),
            entities = node.list("entities", ::entity),
            events = node.list("events", ::event),
            operations = node.list("operations", ::operation),
            agentTools = node.list("agentTools", ::agentTool),
            errors = node.list("errors", ::error),
            ui = node.get("ui")?.let(::ui),
            localization = node.get("localization")?.let { ManifestLocalization(it.text("defaultCulture"), it.texts("resources")) },
            jobs = node.list("jobs", ::job),
        )

    // The schema checks the shapes; a duration it accepts can still be too long for java.time, which is a problem here.
    private fun job(node: JsonNode): ManifestJob {
        val name = node.text("name")
        val retry = node.get("retry")
        return ManifestJob(
            name = name,
            tenancy = ManifestJob.Tenancy.fromWireName(node.text("tenancy")) ?: ManifestJob.Tenancy.HOST,
            displayName = node.textOrNull("displayName"),
            description = node.textOrNull("description"),
            schedule =
                node.get("schedule")?.let {
                    ManifestJob.Schedule(it.text("cron"), it.textOrNull("timeZone") ?: "UTC", it.textOrNull("calendar"))
                },
            timeout = duration(node.textOrNull("timeout"), "job \"$name\" timeout") ?: ManifestJob.DEFAULT_TIMEOUT,
            retry =
                ManifestJob.Retry(
                    // The schema bounds it to 1..20.
                    maxAttempts = retry?.get("maxAttempts")?.decimalValue()?.toInt() ?: ManifestJob.DEFAULT_MAX_ATTEMPTS,
                    backoff = duration(retry?.textOrNull("backoff"), "job \"$name\" retry backoff") ?: ManifestJob.DEFAULT_BACKOFF,
                ),
            missedRuns = if (node.textOrNull("missedRuns") == "skip") ManifestJob.MissedRuns.SKIP else ManifestJob.MissedRuns.RUN_ONCE,
            runPermission = node.textOrNull("runPermission"),
            queue = node.get("queue")?.booleanValue() ?: false,
            declaresMissedRuns = node.get("missedRuns") != null,
        )
    }

    private fun duration(
        text: String?,
        what: String,
    ): Duration? =
        text?.let {
            try {
                Duration.parse(it)
            } catch (_: DateTimeException) {
                null.also { problems += "$what \"$text\" is not a duration that fits java.time" }
            } catch (_: ArithmeticException) {
                null.also { problems += "$what \"$text\" is not a duration that fits java.time" }
            }
        }

    // The schema's pattern is looser than SemVer 2.0.0 (it allows `1.0.0-01`, and numbers beyond a Long), so a version
    // it accepts can still be refused here. The placeholder is never returned: the problem stops the manifest.
    private fun version(text: String): SemanticVersion =
        SemanticVersion.parseOrNull(text)
            ?: SemanticVersion.parse("0.0.0").also {
                problems += "version \"$text\" is not a Semantic Versioning 2.0.0 version whose numbers fit 64 bits"
            }

    private fun feature(node: JsonNode) =
        ManifestFeature(
            name = node.text("name"),
            valueType = FeatureValueType.valueOf(node.text("valueType").uppercase()),
            displayName = node.textOrNull("displayName"),
            description = node.textOrNull("description"),
            default = node.get("default")?.let { featureDefault(node.text("name"), it) },
        )

    // The schema allows a boolean, an integer or a string here; an integer beyond 64 bits is the one value it accepts
    // that a feature cannot hold, so it becomes a problem and the default is left out (the manifest is refused anyway).
    private fun featureDefault(
        name: String,
        node: JsonNode,
    ): ManifestValue? =
        when (val value = value(node)) {
            is ManifestValue.Number -> {
                null.also {
                    problems +=
                        "feature \"$name\" has the default ${value.value.toPlainString()}, which does not fit 64 bits"
                }
            }

            else -> {
                value
            }
        }

    private fun setting(node: JsonNode) =
        ManifestSetting(
            name = node.text("name"),
            valueType = ManifestSetting.ValueType.valueOf(node.text("valueType").uppercase()),
            displayName = node.textOrNull("displayName"),
            description = node.textOrNull("description"),
            default = node.get("default")?.let { value(it) },
            scope = ManifestSetting.Scope.valueOf((node.textOrNull("scope") ?: "global").uppercase()),
        )

    private fun ui(node: JsonNode) =
        ManifestUi(
            routes = node.list("routes") { ManifestUi.Route(it.text("path"), it.textOrNull("titleKey"), it.textOrNull("permission")) },
            menu =
                node.list("menu") {
                    ManifestUi.MenuItem(
                        key = it.text("key"),
                        titleKey = it.text("titleKey"),
                        route = it.textOrNull("route"),
                        permission = it.textOrNull("permission"),
                        order = it.get("order")?.let { order -> long(order, "ui menu item \"${it.text("key")}\" order") },
                        parent = it.textOrNull("parent"),
                    )
                },
        )

    // A whole number that fits 64 bits is an Integer; any other number is a Number, which a `number` setting accepts
    // and the checks refuse for an `integer` one, naming the 64-bit limit when that is why.
    private fun value(node: JsonNode): ManifestValue =
        when {
            node.isBoolean -> {
                ManifestValue.Bool(node.booleanValue())
            }

            node.isString -> {
                ManifestValue.Text(node.stringValue())
            }

            else -> {
                node.decimalValue().let {
                    runCatching { ManifestValue.Integer(it.longValueExact()) }.getOrElse { _ ->
                        ManifestValue.Number(it)
                    }
                }
            }
        }

    private fun long(
        node: JsonNode,
        what: String,
    ): Long? {
        val value = node.decimalValue()
        return runCatching { value.longValueExact() }.getOrNull()
            ?: null.also { problems += "$what $value is not a whole number that fits 64 bits" }
    }
}

private fun permission(node: JsonNode) =
    ManifestPermission(
        name = node.text("name"),
        displayName = node.textOrNull("displayName"),
        description = node.textOrNull("description"),
        parent = node.textOrNull("parent"),
        scope = if (node.textOrNull("scope") == "host") ManifestPermission.Scope.HOST else ManifestPermission.Scope.TENANT,
        heldByEveryone = node.get("heldByEveryone")?.booleanValue() ?: false,
    )

private fun entity(node: JsonNode) =
    ManifestEntity(
        name = node.text("name"),
        description = node.textOrNull("description"),
        tenancy = tenancy(node.textOrNull("tenancy")),
        boundTenant = node.textOrNull("tenancy") == "boundTenant",
        softDelete = node.get("softDelete")?.booleanValue() ?: false,
        auditing = node.get("auditing")?.booleanValue() ?: true,
        import = node.get("import")?.booleanValue() ?: false,
        bulk = node.get("bulk")?.booleanValue() ?: false,
        publicImages = node.get("publicImages")?.booleanValue() ?: false,
        linesOf = node.textOrNull("linesOf"),
        history = node.get("history")?.booleanValue() ?: false,
        auditReads = node.get("auditReads")?.booleanValue() ?: false,
        sensitiveProperties = node.texts("sensitiveProperties"),
        translatedProperties = node.texts("translatedProperties"),
        recordAccess =
            node.get("recordAccess")?.takeIf { it.isObject }?.let {
                ManifestRecordAccess(
                    rule = ManifestRecordAccess.Rule.valueOf(it.text("rule").uppercase()),
                    readAll = it.text("readAll"),
                    writeAll = it.text("writeAll"),
                )
            },
    )

private fun event(node: JsonNode) =
    ManifestEvent(
        name = node.text("name"),
        direction = ManifestEvent.Direction.valueOf(node.text("direction").uppercase()),
        entity = node.textOrNull("entity"),
        description = node.textOrNull("description"),
        dataSchema = node.textOrNull("dataSchema"),
    )

private fun operation(node: JsonNode) =
    ManifestOperation(
        operationId = node.text("operationId"),
        method = node.text("method"),
        path = node.text("path"),
        description = node.textOrNull("description"),
        permission = node.textOrNull("permission"),
        feature = node.textOrNull("feature"),
        tenancy = tenancy(node.textOrNull("tenancy")),
        entity = node.textOrNull("entity"),
    )

private fun agentTool(node: JsonNode) =
    ManifestAgentTool(
        operation = node.text("operation"),
        description = node.text("description"),
        risk = ManifestAgentTool.Risk.valueOf(node.text("risk").uppercase()),
        requiresApproval = node.get("requiresApproval")?.booleanValue() ?: false,
    )

private fun error(node: JsonNode) =
    ManifestError(
        code = node.text("code"),
        // The schema bounds it to 400..599, so it fits an Int; 409.0 is an integer in JSON Schema too.
        status = node.get("status").decimalValue().intValueExact(),
        description = node.textOrNull("description"),
        arguments = node.texts("arguments"),
        warning = node.get("warning")?.booleanValue() ?: false,
        permission = node.textOrNull("permission"),
    )

private fun tenancy(text: String?): ManifestTenancy = if (text == "none") ManifestTenancy.NONE else ManifestTenancy.TENANT_SCOPED

private fun JsonNode.text(name: String): String = get(name).stringValue()

private fun JsonNode.textOrNull(name: String): String? = get(name)?.stringValue()

private fun JsonNode.texts(name: String): List<String> = get(name)?.values()?.map { it.stringValue() }.orEmpty()

private fun <T> JsonNode.list(
    name: String,
    item: (JsonNode) -> T,
): List<T> = get(name)?.values()?.map(item).orEmpty()
