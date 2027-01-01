package com.eolentislabs.eolent.kernel.errors

import com.eolentislabs.eolent.kernel.modules.ModuleSet
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.security.MessageDigest
import java.util.Base64
import java.util.SortedSet
import java.util.TreeSet

/**
 * The record that a warning is about: the audit entry of the record lists a warning that was passed, and the key of a
 * warning about a record that exists names it. A record that is being created has another id on every request, so its id
 * is not part of the key.
 */
public class WarningRecord private constructor(
    public val id: String,
    public val exists: Boolean,
) {
    public companion object {
        /** A record that this request creates. */
        public fun creating(id: Any): WarningRecord = WarningRecord(id.toString(), false)

        /** A record that this request changes, deletes or acts on. */
        public fun existing(id: Any): WarningRecord = WarningRecord(id.toString(), true)
    }
}

/**
 * The confirmation keys of the current call (hub `spec/warnings.md`), and which warnings were passed with them. The web
 * layer binds them from `Eolent-Confirm`. Outside a scope that bound them, in a job or for a message of another system,
 * nobody can confirm and a warning is an error; the same in a batch ([without]). A module that calls another one in the
 * same process passes the keys with [run].
 */
public object Confirmations {
    /** The header with the keys, comma-separated. */
    public const val HEADER: String = "Eolent-Confirm"

    private class Scope(
        val keys: Set<String>?,
    ) {
        val passed: MutableMap<String, SortedSet<String>> = HashMap()
    }

    private val SCOPE: ScopedValue<Scope> = ScopedValue.newInstance()

    private val scope: Scope? get() = if (SCOPE.isBound) SCOPE.get() else null

    /** The keys of the current call, or null when nothing can be confirmed here. */
    public val keys: Set<String>? get() = scope?.keys

    /** The keys of the values of the header. An empty header gives no key. */
    public fun parse(values: Iterable<String>): Set<String> =
        values.flatMap { it.split(',') }.map(String::trim).filterTo(LinkedHashSet()) { it.isNotEmpty() }

    /** Runs [block] with [keys] as the confirmations of the call. */
    public fun <T> run(
        keys: Set<String>,
        block: () -> T,
    ): T = bound(Scope(keys), block)

    /** Runs [block] where nothing can be confirmed: an import, a load, a request on many records. */
    public fun <T> without(block: () -> T): T = bound(Scope(null), block)

    private fun <T> bound(
        scope: Scope,
        block: () -> T,
    ): T = ScopedValue.where(SCOPE, scope).call<T, RuntimeException> { block() }

    /** Notes that the warning [code] about the record [recordId] was passed. */
    internal fun passed(
        recordId: String,
        code: String,
    ) {
        scope?.passed?.getOrPut(recordId) { TreeSet() }?.add(code)
    }

    /** The codes passed for a record, once: the first audit entry of the record takes them. */
    internal fun take(recordId: String): Set<String> = scope?.passed?.remove(recordId).orEmpty()

    /** A repeated attempt of a unit of work asks its rules again. */
    public fun forget() {
        scope?.passed?.clear()
    }
}

/** The warnings of the rules of a module (hub `spec/warnings.md`): refusals that a person may confirm. */
public interface Warnings {
    /**
     * A rule found what [code] warns about. Nothing is added when the caller sent the key of this warning; otherwise an
     * item is added to [problems], with a key when the caller may confirm it here and without one (an error) when not.
     * Call it inside the transaction of the change, on every attempt, and before the change is recorded in the audit log.
     *
     * @param record the record that the request is about.
     * @param code an error code that the manifest declares with `"warning": true`.
     * @param facts what the rule looked at: the values and ids that decide the warning, never a time or anything that
     *   differs on a repeat. Lines need facts that tell them apart.
     * @throws IllegalArgumentException the code is not declared as a warning.
     */
    @Suppress("LongParameterList")
    public fun add(
        problems: MutableList<ValidationItem>,
        record: WarningRecord,
        code: ErrorCode,
        facts: List<Any?>,
        location: ProblemLocation = ProblemLocation.Request,
        arguments: Map<String, Any?> = emptyMap(),
    )
}

/** [Warnings] over the manifests of [modules]; [mayConfirm] says whether the current caller holds a permission. */
public class DeclaredWarnings(
    private val modules: ModuleSet,
    private val mayConfirm: (String) -> Boolean,
) : Warnings {
    override fun add(
        problems: MutableList<ValidationItem>,
        record: WarningRecord,
        code: ErrorCode,
        facts: List<Any?>,
        location: ProblemLocation,
        arguments: Map<String, Any?>,
    ) {
        val declared = modules.manifests.flatMap { it.errors }.firstOrNull { it.code == code.value }
        require(declared != null && declared.warning) {
            "\"${code.value}\" is not declared as a warning: its entry in \"errors\" of the manifest needs \"warning\": true."
        }
        val sent = Confirmations.keys
        val confirmable = sent != null && declared.permission?.let(mayConfirm) != false
        val key = if (confirmable) key(code, record, facts) else null
        if (key != null && key in sent.orEmpty()) {
            Confirmations.passed(record.id, code.value)
        } else {
            problems += ValidationItem(code, location, arguments = arguments, confirm = key)
        }
    }

    private fun key(
        code: ErrorCode,
        record: WarningRecord,
        facts: List<Any?>,
    ): String {
        val seen = JsonNodeFactory.instance.arrayNode()
        seen.add(code.value)
        seen.add(record.id.takeIf { record.exists })
        facts.forEach { seen.fact(it) }
        val hash = MessageDigest.getInstance("SHA-256").digest(seen.toString().toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash.copyOf(KEY_BYTES))
    }

    // 10, 10.0 and 10.00 are the same fact: a value read from the database need not have the scale of the one that was typed.
    private fun ArrayNode.fact(value: Any?) {
        when (value) {
            null -> addNull()
            is Boolean -> add(value)
            is Number -> add(BigDecimal(value.toString()).stripTrailingZeros().toPlainString())
            is Iterable<*> -> addArray().also { nested -> value.forEach { nested.fact(it) } }
            else -> add(value.toString())
        }
    }

    private companion object {
        const val KEY_BYTES = 24
    }
}
