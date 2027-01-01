@file:Suppress("TooManyFunctions") // The checks of a manifest, one function each.

package com.eolentislabs.eolent.kernel.manifest

import com.eolentislabs.eolent.kernel.access.BoundCreatePermissions
import com.eolentislabs.eolent.kernel.access.EveryonePermissions
import com.eolentislabs.eolent.kernel.access.FeatureValueType
import com.eolentislabs.eolent.kernel.audit.AuditRedaction
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.HttpStatuses
import com.eolentislabs.eolent.kernel.jobs.BuiltInCalendars
import com.eolentislabs.eolent.kernel.versioning.VersionRange
import java.time.ZoneId

/**
 * The rules for one manifest that JSON Schema cannot express. The same rules as the hub's `scripts/manifest-checks.mjs`,
 * plus what an implementation adds: the PascalCase segments of ADR 0004, defaults that match their `valueType`, the
 * event naming of `spec/events.md`, module error statuses of `spec/error-format.md` section 2, and the refusal of
 * `auditReads` that `spec/audit.md` requires of an implementation that does not support it.
 */
internal object ManifestChecks {
    private val PASCAL_SEGMENTS = Regex("^[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)+$")
    private val MODULE_STATUSES = HttpStatuses.MODULE_CODES

    fun check(
        manifest: ModuleManifest,
        options: ManifestOptions,
    ): List<String> {
        val problems = mutableListOf<String>()
        checkNames(manifest, problems)
        checkDependencies(manifest, problems)
        checkDuplicates(manifest, problems)
        checkDefaults(manifest, problems)
        checkPermissions(manifest, problems)
        checkOperations(manifest, problems)
        checkEveryoneWrites(manifest, problems)
        checkBoundCreates(manifest, problems)
        checkAgentTools(manifest, problems)
        checkEntitiesAndEvents(manifest, options, problems)
        checkUi(manifest, problems)
        checkJobs(manifest, problems)
        checkSecrets(manifest, problems)
        checkTranslations(manifest, problems)
        ImportChecks.check(manifest, problems)
        LinesChecks.check(manifest, problems)
        return problems
    }

    private fun checkNames(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val prefix = manifest.pascalName + "."
        if (manifest.name == "eolent" || manifest.name.startsWith("eolent.")) {
            problems += "module name \"${manifest.name}\" uses the reserved namespace \"eolent\""
        }
        val named =
            manifest.permissions.map { "permission" to it.name } +
                manifest.features.map { "feature" to it.name } +
                manifest.settings.map { "setting" to it.name } +
                manifest.jobs.map { "job" to it.name }
        for ((kind, name) in named) {
            when {
                !name.startsWith(prefix) -> problems += "$kind \"$name\" must start with \"$prefix\""
                !PASCAL_SEGMENTS.matches(name) -> problems += "$kind \"$name\" must be PascalCase segments separated by dots (ADR 0004)"
            }
        }
        for (error in manifest.errors) {
            when {
                error.code == ErrorCode.PLATFORM_PREFIX || error.code.startsWith(ErrorCode.PLATFORM_PREFIX + ".") -> {
                    problems += "error code \"${error.code}\" uses the reserved namespace \"${ErrorCode.PLATFORM_PREFIX}\""
                }

                !error.code.startsWith(prefix) -> {
                    problems += "error code \"${error.code}\" must start with \"$prefix\""
                }
            }
            if (error.status !in MODULE_STATUSES) {
                problems +=
                    "error code \"${error.code}\" has status ${error.status}; a module code is 400 (a validation item), " +
                    "403 (a rule of the module), 409 or 422, " +
                    "every other status uses its platform code (spec/error-format.md section 2)"
            }
            WarningChecks.problem(manifest, error)?.let { problems += "error code \"${error.code}\" $it" }
        }
        for (event in manifest.events.filter { it.direction == ManifestEvent.Direction.PUBLISHES }) {
            if (!event.name.startsWith(manifest.name + ".")) {
                problems +=
                    "event \"${event.name}\" is published by \"${manifest.name}\" and must start with \"${manifest.name}.\" (spec/events.md)"
            }
        }
    }

    // The module set checks that the range holds for the installed version; here only that it can be read.
    private fun checkDependencies(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        for (dependency in manifest.dependencies) {
            val range = dependency.versionRange ?: continue
            if (VersionRange.parseOrNull(range) == null) {
                problems += "dependency \"${dependency.name}\" has version range \"$range\", which is not a version range"
            }
        }
    }

    private fun checkDuplicates(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        fun duplicates(
            kind: String,
            values: List<String>,
        ) {
            val seen = mutableSetOf<String>()
            values.filterNot(seen::add).distinct().forEach { problems += "duplicate $kind \"$it\"" }
        }
        duplicates("permission", manifest.permissions.map { it.name })
        duplicates("feature", manifest.features.map { it.name })
        duplicates("setting", manifest.settings.map { it.name })
        duplicates("entity", manifest.entities.map { it.name })
        duplicates("event", manifest.events.map { "${it.name} ${it.direction.name.lowercase()}" })
        duplicates("error code", manifest.errors.map { it.code })
        duplicates("operationId", manifest.operations.map { it.operationId })
        duplicates("method and path", manifest.operations.map { "${it.method} ${it.path}" })
        duplicates("agent tool", manifest.agentTools.map { it.operation })
        duplicates("job", manifest.jobs.map { it.name })
    }

    private fun checkDefaults(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        for (feature in manifest.features) {
            val default = feature.default ?: continue
            if (!matches(feature.valueType, default)) problems += mismatch("feature", feature.name, default, feature.valueType.name)
        }
        for (setting in manifest.settings) {
            val default = setting.default ?: continue
            if (!matches(setting.valueType, default)) problems += mismatch("setting", setting.name, default, setting.valueType.name)
        }
    }

    private fun checkPermissions(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val byName = manifest.permissions.associateBy { it.name }
        for (permission in manifest.permissions) {
            if (permission.heldByEveryone) {
                // The Everyone role holds tenant permissions of the spec's list only (spec/permissions.md section 2).
                if (permission.scope != ManifestPermission.Scope.TENANT) {
                    problems +=
                        "permission \"${permission.name}\" is held by everyone but has scope \"host\"; only a tenant permission can be"
                }
                if (EveryonePermissions.LIST.none { it.value == permission.name }) {
                    problems +=
                        "permission \"${permission.name}\" is held by everyone but is not on the list in spec/permissions.md section 2"
                }
            }
            if (permission.parent != null && permission.parent !in byName) {
                problems += "permission \"${permission.name}\" has undeclared parent \"${permission.parent}\""
            }
            // Only permissions on the cycle itself are reported, not those that merely lead into it.
            if (isOnCycle(permission.name, byName)) problems += "permission \"${permission.name}\" has a cyclic parent chain"
        }
    }

    private fun checkOperations(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val permissions = manifest.permissions.map { it.name }.toSet()
        val features = manifest.features.associateBy { it.name }
        val entities = manifest.entities.associateBy { it.name }
        val idPrefix = Regex("^" + Regex.escape(manifest.camelName) + "[A-Z]")
        for (operation in manifest.operations) {
            val id = operation.operationId
            if (!idPrefix.containsMatchIn(id)) {
                problems += "operationId \"$id\" must start with \"${manifest.camelName}\" followed by a capital letter"
            }
            if (operation.permission != null && operation.permission !in permissions) {
                problems += "operation \"$id\" names undeclared permission \"${operation.permission}\""
            }
            if (operation.feature != null) {
                val feature = features[operation.feature]
                when {
                    feature == null -> {
                        problems += "operation \"$id\" names undeclared feature \"${operation.feature}\""
                    }

                    feature.valueType != FeatureValueType.BOOLEAN -> {
                        problems += "operation \"$id\" names feature \"${operation.feature}\" that is not boolean"
                    }
                }
                if (operation.tenancy !=
                    ManifestTenancy.TENANT_SCOPED
                ) {
                    problems += "operation \"$id\" has a feature but is not tenantScoped"
                }
            }
            if (operation.entity != null) {
                val entity = entities[operation.entity]
                when {
                    entity == null -> {
                        problems += "operation \"$id\" names undeclared entity \"${operation.entity}\""
                    }

                    entity.tenancy != operation.tenancy -> {
                        val entityTenancy = "its entity \"${operation.entity}\" has \"${tenancyName(entity.tenancy)}\""
                        problems += "operation \"$id\" has tenancy \"${tenancyName(operation.tenancy)}\" but $entityTenancy"
                    }
                }
            }
        }
    }

    // A permission held by everyone cannot change a boundTenant entity (spec/permissions.md section 2): the rule that nobody
    // holds it outside the bound tenant is not overridden by a role every user holds.
    private fun checkEveryoneWrites(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val everyone =
            manifest.permissions
                .filter { it.heldByEveryone }
                .map { it.name }
                .toSet()
        val bound =
            manifest.entities
                .filter { it.boundTenant }
                .map { it.name }
                .toSet()
        for (operation in manifest.operations) {
            if (operation.method != "GET" && operation.entity in bound && operation.permission in everyone) {
                problems += "operation \"${operation.operationId}\" changes boundTenant entity \"${operation.entity}\" but its " +
                    "permission \"${operation.permission}\" is held by everyone"
            }
        }
    }

    private fun checkAgentTools(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val operations = manifest.operations.associateBy { it.operationId }
        for (tool in manifest.agentTools) {
            val operation = operations[tool.operation]
            when {
                operation == null -> {
                    problems += "agent tool names undeclared operation \"${tool.operation}\""
                }

                operation.method != "GET" && tool.risk == ManifestAgentTool.Risk.LOW -> {
                    problems += "agent tool \"${tool.operation}\" changes data and cannot have risk \"low\""
                }

                operation.method == "DELETE" && tool.risk != ManifestAgentTool.Risk.HIGH -> {
                    problems += "agent tool \"${tool.operation}\" deletes data and must have risk \"high\""
                }
            }
        }
    }

    private fun checkEntitiesAndEvents(
        manifest: ModuleManifest,
        options: ManifestOptions,
        problems: MutableList<String>,
    ) {
        if (!options.supportsAuditReads) {
            for (entity in manifest.entities.filter { it.auditReads }) {
                problems += "entity \"${entity.name}\" sets auditReads, which this host does not support (spec/audit.md: a manifest " +
                    "that sets it is refused, so data is never believed to be audited when it is not)"
            }
        }
        val tenantPermissions =
            manifest.permissions
                .filter { it.scope == ManifestPermission.Scope.TENANT }
                .map { it.name }
                .toSet()
        for (entity in manifest.entities) {
            val access = entity.recordAccess ?: continue
            if (entity.tenancy !=
                ManifestTenancy.TENANT_SCOPED
            ) {
                problems += "entity \"${entity.name}\" has recordAccess but is not tenantScoped"
            }
            if (access.readAll ==
                access.writeAll
            ) {
                problems += "entity \"${entity.name}\" recordAccess readAll and writeAll must be two permissions"
            }
            for ((key, name) in listOf("readAll" to access.readAll, "writeAll" to access.writeAll)) {
                when {
                    manifest.permissions.none { it.name == name } -> {
                        problems += "entity \"${entity.name}\" recordAccess.$key names undeclared permission \"$name\""
                    }

                    name !in tenantPermissions -> {
                        problems += "entity \"${entity.name}\" recordAccess.$key \"$name\" must be a tenant permission"
                    }
                }
            }
        }
        checkHistory(manifest, tenantPermissions, problems)
        BulkChecks(manifest, tenantPermissions, problems).run()
        val entities = manifest.entities.map { it.name }.toSet()
        for (event in manifest.events) {
            if (event.entity != null && event.entity !in entities) {
                problems += "event \"${event.name}\" names undeclared entity \"${event.entity}\""
            }
        }
    }

    private fun checkUi(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val permissions = manifest.permissions.map { it.name }.toSet()
        for (route in manifest.ui?.routes.orEmpty()) {
            if (route.permission != null && route.permission !in permissions) {
                problems += "ui route \"${route.path}\" names undeclared permission \"${route.permission}\""
            }
        }
        for (item in manifest.ui?.menu.orEmpty()) {
            if (item.permission != null && item.permission !in permissions) {
                problems += "ui menu item \"${item.key}\" names undeclared permission \"${item.permission}\""
            }
        }
    }
}

// The rules of spec/jobs.md section 2 that the schema cannot express. The cron expression is read in full by the
// scheduler at startup; here only what the contract leaves out of it (seconds, L, W, #, ?, macros) is refused.
// spec/history.md section 1: audited tenant data, and the permission Module.Plural.ReadHistory, scope tenant. The plural
// is the one of the entity's read by id, when the operations are listed.
private fun checkHistory(
    manifest: ModuleManifest,
    tenantPermissions: Set<String>,
    problems: MutableList<String>,
) {
    for (entity in manifest.entities.filter { it.history }) {
        if (!entity.auditing || entity.tenancy == ManifestTenancy.NONE) {
            problems += "entity \"${entity.name}\" declares history, so it must be audited tenant data: its history is read " +
                "from the audit log"
        }
        val read =
            manifest.operations
                .firstOrNull {
                    it.entity == entity.name && it.method == "GET" && it.path.endsWith('}') && it.permission?.endsWith(READ) == true
                }?.permission
        val expected = read?.removeSuffix(READ)?.let { "$it$READ_HISTORY" }
        val declared =
            if (expected == null) {
                tenantPermissions.any { it.startsWith("${manifest.pascalName}.") && it.endsWith(READ_HISTORY) }
            } else {
                expected in tenantPermissions
            }
        if (!declared) {
            val missing = expected ?: "${manifest.pascalName}.<Plural>$READ_HISTORY"
            problems += "entity \"${entity.name}\" declares history but the module declares no tenant permission \"$missing\""
        }
    }
}

private const val READ = ".Read"
private const val READ_HISTORY = ".ReadHistory"

private fun checkJobs(
    manifest: ModuleManifest,
    problems: MutableList<String>,
) {
    val permissions = manifest.permissions.associateBy { it.name }
    for (job in manifest.jobs) {
        val what = "job \"${job.name}\""
        checkRunPermission(job, what, permissions, problems)
        checkQueuedJob(job, what, problems)
        if (job.timeout.isZero || job.timeout.isNegative) problems += "$what has a timeout of zero"
        job.schedule?.let { checkSchedule(it, what, problems) }
    }
}

// A queued job has no times of its own, is always of a tenant, and needs a permission to run a failed entry again
// (hub spec/jobs.md section 9).
private fun checkQueuedJob(
    job: ManifestJob,
    what: String,
    problems: MutableList<String>,
) {
    if (!job.queue) return
    if (job.schedule != null) problems += "$what is queued and must not declare \"schedule\""
    if (job.declaresMissedRuns || job.missedRuns != ManifestJob.MissedRuns.RUN_ONCE) {
        problems += "$what is queued and must not declare \"missedRuns\""
    }
    if (job.tenancy == ManifestJob.Tenancy.HOST) {
        problems += "$what is queued, so its tenancy must be \"perTenant\" or \"boundTenant\""
    }
    if (job.runPermission == null) problems += "$what is queued and must declare a \"runPermission\""
}

private fun checkRunPermission(
    job: ManifestJob,
    what: String,
    permissions: Map<String, ManifestPermission>,
    problems: MutableList<String>,
) {
    val name = job.runPermission ?: return
    val permission = permissions[name]
    val wanted = if (job.tenancy == ManifestJob.Tenancy.HOST) ManifestPermission.Scope.HOST else ManifestPermission.Scope.TENANT
    when {
        permission == null -> {
            problems += "$what names undeclared runPermission \"$name\""
        }

        permission.scope != wanted -> {
            problems += "$what has tenancy \"${job.tenancy.wireName}\", so its runPermission \"$name\" " +
                "must have scope \"${wanted.name.lowercase()}\""
        }
    }
}

private fun checkSchedule(
    schedule: ManifestJob.Schedule,
    what: String,
    problems: MutableList<String>,
) {
    CRON_EXTENSIONS.find(CRON_NAMES.replace(schedule.cron, ""))?.let {
        problems += "$what has the cron expression \"${schedule.cron}\", which uses \"${it.value}\"; " +
            "the contract has five fields without L, W, #, ? or macros (spec/jobs.md section 3)"
    }
    if (schedule.timeZone !in ZoneId.getAvailableZoneIds()) {
        problems += "$what has the time zone \"${schedule.timeZone}\", which is not an IANA time zone name"
    }
    val calendar = schedule.calendar
    if (calendar != null && calendar.startsWith(BuiltInCalendars.RESERVED_PREFIX) && calendar !in BuiltInCalendars.NAMES) {
        problems += "$what names the calendar \"$calendar\"; names starting with \"${BuiltInCalendars.RESERVED_PREFIX}\" are " +
            "reserved for the built-in calendars ${BuiltInCalendars.NAMES.joinToString()} (spec/jobs.md section 6)"
    }
}

// A translated text is kept in a table of its own and searched, so it is never a secret, and the tenant's languages come from
// the localization module (spec/content-languages.md section 1).
private fun checkTranslations(
    manifest: ModuleManifest,
    problems: MutableList<String>,
) {
    for (entity in manifest.entities.filter { it.translatedProperties.isNotEmpty() }) {
        for (property in entity.translatedProperties.filter { AuditRedaction.isSecret(it, entity.sensitiveProperties) }) {
            problems += "entity \"${entity.name}\" translates \"$property\", which is a secret or sensitive property"
        }
        if (manifest.name != LOCALIZATION && manifest.dependencies.none { it.name == LOCALIZATION }) {
            problems += "entity \"${entity.name}\" has translatedProperties, so the module must depend on \"$LOCALIZATION\""
        }
    }
}

private const val LOCALIZATION = "localization"

// A secret is set per deployment or tenant by an operator, never per user, and has no default (spec/settings.md section 2).
// The schema says so too; the messages here say why.
private fun checkSecrets(
    manifest: ModuleManifest,
    problems: MutableList<String>,
) {
    for (setting in manifest.settings.filter { it.valueType == ManifestSetting.ValueType.SECRET }) {
        if (setting.scope == ManifestSetting.Scope.USER) {
            problems += "secret setting \"${setting.name}\" has scope \"user\"; a secret is set for the deployment or a tenant"
        }
        if (setting.default != null) problems += "secret setting \"${setting.name}\" has a default; a secret has none"
    }
}

private val CRON_EXTENSIONS = Regex("[LW#?@]")

// Month and day names (JUL, WED) contain letters of the extensions; they are removed before the extensions are looked for.
private val CRON_NAMES = Regex("(?i)\\b(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC|SUN|MON|TUE|WED|THU|FRI|SAT)\\b")

private fun matches(
    type: FeatureValueType,
    default: ManifestValue,
): Boolean =
    when (type) {
        FeatureValueType.BOOLEAN -> default is ManifestValue.Bool
        FeatureValueType.INTEGER -> default is ManifestValue.Integer
        FeatureValueType.STRING -> default is ManifestValue.Text
    }

private fun matches(
    type: ManifestSetting.ValueType,
    default: ManifestValue,
): Boolean =
    when (type) {
        ManifestSetting.ValueType.BOOLEAN -> default is ManifestValue.Bool
        ManifestSetting.ValueType.INTEGER -> default is ManifestValue.Integer
        ManifestSetting.ValueType.NUMBER -> default is ManifestValue.Integer || default is ManifestValue.Number
        ManifestSetting.ValueType.STRING -> default is ManifestValue.Text
        ManifestSetting.ValueType.SECRET -> false
    }

private fun mismatch(
    kind: String,
    name: String,
    default: ManifestValue,
    valueType: String,
): String =
    if (valueType == "INTEGER" && default is ManifestValue.Number && default.value.stripTrailingZeros().scale() <= 0) {
        "$kind \"$name\" has the default ${default.value.toPlainString()}, a whole number that does not fit 64 bits"
    } else {
        "$kind \"$name\" has a default of kind ${default::class.simpleName} that does not match its valueType \"${valueType.lowercase()}\""
    }

/** Whether following the parents from [start] comes back to [start]. Stops at an undeclared parent or a repeat. */
private fun isOnCycle(
    start: String,
    byName: Map<String, ManifestPermission>,
): Boolean {
    val seen = mutableSetOf(start)
    var ancestor = byName[start]?.parent
    while (ancestor != null && ancestor in byName && seen.add(ancestor)) ancestor = byName.getValue(ancestor).parent
    return ancestor == start
}

// A permission is checked by its name alone, and one that creates boundTenant rows passes no check outside the bound
// tenant: shared with an operation of another entity, or of none, it would take that one away too (spec/permissions.md
// section 4).
private fun checkBoundCreates(
    manifest: ModuleManifest,
    problems: MutableList<String>,
) {
    val others =
        manifest.entities
            .filterNot { it.boundTenant }
            .map { it.name }
            .toSet()
    for (create in BoundCreatePermissions.creates(manifest)) {
        val sharing = manifest.operations.filter { it.permission == create.permission }
        for (other in sharing.filter { it.entity == null || it.entity in others }) {
            val shared = "the permission ${create.permission} of ${create.operationId}, which creates boundTenant rows"
            val of = other.entity?.let { " of entity $it" }.orEmpty()
            problems += "operation ${other.operationId}$of has $shared and passes only in the bound " +
                "tenant: give it a permission of its own"
        }
    }
}

private fun tenancyName(tenancy: ManifestTenancy): String = if (tenancy == ManifestTenancy.NONE) "none" else "tenantScoped"
