package com.eolentislabs.eolent.settings.application

import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestSetting
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Instant

/** A setting as the operations show it (hub `spec/settings.md` section 3); a secret never has a [value]. */
public data class SettingView(
    val setting: ManifestSetting,
    /** The value that applies at the operation's level; null for a secret. */
    val value: ManifestValue?,
    /** Whether a value is set at exactly that level. */
    val isSet: Boolean,
    /** For a secret: when its value was last changed. */
    val updatedAt: Instant?,
)

/**
 * The operations of the settings module. [host] chooses the deployment's (global) values of every declared setting, or
 * the current tenant's values of the settings that can be set per tenant (`tenant` and `user` scope). A secret is
 * write-only: no operation returns its value, and its change is audited redacted, whatever its name (hub ADR 0020).
 */
public class SettingsService(
    modules: ModuleSet,
    private val settings: Settings,
    private val unitOfWork: UnitOfWork,
    private val audit: AuditTrail?,
) {
    private val declared: List<ManifestSetting> = modules.manifests.flatMap { it.settings }.sortedBy { it.name }

    public fun list(host: Boolean): List<SettingView> {
        val context = context(host)
        return declared.filter { visible(it, host) }.map { view(it, host, context) }
    }

    /** One setting; `404` for a name no module declares, or a `global` setting on the tenant operations. */
    public fun get(
        name: String,
        host: Boolean,
    ): SettingView = view(find(name, host), host, context(host))

    /** Sets the value at the operation's level; [value] is the body's `value`, of the setting's type. */
    public fun set(
        name: String,
        host: Boolean,
        value: JsonNode?,
    ): SettingView {
        val setting = find(name, host)
        val context = context(host)
        val parsed = parse(setting, value) ?: throw invalidValue()
        val level = level(host)
        unitOfWork.run { outbox ->
            val before = settings.storedAt(name, level, context)
            settings.set(name, level, parsed, context)
            record(outbox, setting, host, before, json(parsed))
        }
        return view(setting, host, context)
    }

    /** Clears the value at the operation's level, so the next level applies; not an error when none is set. */
    public fun clear(
        name: String,
        host: Boolean,
    ) {
        val setting = find(name, host)
        val context = context(host)
        val level = level(host)
        unitOfWork.run { outbox ->
            // One read of the store says whether there is a value and what it is. A write of another request between this
            // read and the removal is not detected: the audit entry then names the value that was read.
            val before = settings.storedAt(name, level, context) ?: return@run
            settings.remove(name, level, context)
            record(outbox, setting, host, before, null)
        }
    }

    private fun record(
        outbox: com.eolentislabs.eolent.kernel.outbox.Outbox,
        setting: ManifestSetting,
        host: Boolean,
        before: JsonNode?,
        after: JsonNode?,
    ) {
        val change =
            when {
                isSecret(setting) -> AuditChange.secret(VALUE)
                before == null -> AuditChange.created(VALUE, after!!)
                after == null -> AuditChange.removed(VALUE, before)
                else -> AuditChange.changed(VALUE, before, after)
            }
        audit?.recordChange(
            outbox,
            MODULE,
            if (host) "HostSettingValue" else "SettingValue",
            AuditKind.UPDATE,
            setting.name,
            listOf(change),
        )
    }

    private fun view(
        setting: ManifestSetting,
        host: Boolean,
        context: SettingContext,
    ): SettingView {
        val state = settings.state(setting.name, level(host), context)
        return if (isSecret(setting)) {
            SettingView(setting, null, state.isSet, state.updatedAt.takeIf { state.isSet })
        } else {
            SettingView(setting, settings.value(setting.name, context), state.isSet, null)
        }
    }

    private fun find(
        name: String,
        host: Boolean,
    ): ManifestSetting = declared.firstOrNull { it.name == name && visible(it, host) } ?: throw NotFoundException()

    private fun visible(
        setting: ManifestSetting,
        host: Boolean,
    ): Boolean = host || setting.scope != ManifestSetting.Scope.GLOBAL

    // The tenant operations work at the tenant level for the current tenant, user-scoped settings included (their tenant
    // value applies to every user without one of their own); the host operations at the global level.
    private fun context(host: Boolean): SettingContext =
        if (host) SettingContext.GLOBAL else SettingContext(TenantContext.requireTenantId())

    private fun level(host: Boolean): SettingLevel = if (host) SettingLevel.GLOBAL else SettingLevel.TENANT

    private companion object {
        const val MODULE = "settings"
        const val VALUE = "/value"

        fun isSecret(setting: ManifestSetting) = setting.valueType == ManifestSetting.ValueType.SECRET

        fun invalidValue() = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(VALUE))

        // The value of the body, of the setting's type; null when it is not one. An empty secret is refused by Settings.
        fun parse(
            setting: ManifestSetting,
            node: JsonNode?,
        ): ManifestValue? {
            if (node == null || node.isNull) return null
            return when (setting.valueType) {
                ManifestSetting.ValueType.BOOLEAN -> {
                    node.takeIf { it.isBoolean }?.let { ManifestValue.Bool(it.booleanValue()) }
                }

                ManifestSetting.ValueType.INTEGER -> {
                    node
                        .takeIf {
                            it.isIntegralNumber && it.canConvertToLong()
                        }?.let { ManifestValue.Integer(it.longValue()) }
                }

                ManifestSetting.ValueType.NUMBER -> {
                    node.takeIf { it.isNumber }?.let { ManifestValue.Number(it.decimalValue()) }
                }

                ManifestSetting.ValueType.STRING, ManifestSetting.ValueType.SECRET -> {
                    node
                        .takeIf {
                            it.isString
                        }?.let { ManifestValue.Text(it.stringValue()) }
                }
            }
        }

        fun json(value: ManifestValue): JsonNode =
            when (value) {
                is ManifestValue.Bool -> JsonNodeFactory.instance.booleanNode(value.value)
                is ManifestValue.Integer -> JsonNodeFactory.instance.numberNode(value.value)
                is ManifestValue.Number -> JsonNodeFactory.instance.numberNode(value.value)
                is ManifestValue.Text -> JsonNodeFactory.instance.stringNode(value.value)
            }
    }
}
