package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.json.AuditedObject
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Computes change sets (hub `spec/audit.md` section 5) from the API representation of a resource before and after a
 * change. The data layer turns entities into these trees; this object only compares them.
 *
 * A property is recorded as redacted, never with its value, when its name is secret ([AuditRedaction.isSecret]). When an
 * update changes two objects, they are compared property by property, with paths such as `/credentials/username`, so
 * only the secret properties inside are redacted and the others are recorded. A value that is recorded whole (a
 * property of a create, an array, or a value whose type changes) is redacted whole when it contains a secret property
 * at any depth, so a nested password is never recorded either way.
 *
 * The value of a JSON field ([com.eolentislabs.eolent.kernel.json.JsonField.audited]) is one value: it is recorded
 * whole, before and after, without its secret members.
 */
public object AuditChanges {
    /**
     * The changes from [before] to [after]: for a create ([before] null) one item per property that has a value (not
     * JSON null), for an update one item per property whose value changed. A delete ([after] null) has no change set.
     * [sensitive] are the entity's `sensitiveProperties`.
     */
    public fun between(
        before: ObjectNode?,
        after: ObjectNode?,
        sensitive: Collection<String> = emptyList(),
    ): List<AuditChange> {
        if (after == null) return emptyList()
        val changes = mutableListOf<AuditChange>()
        if (before == null) {
            for ((name, value) in after.properties()) {
                if (value.isNull) continue
                val path = "/" + escape(name)
                changes += if (isSecret(name, value, sensitive)) AuditChange.secret(path) else AuditChange.created(path, value)
            }
        } else {
            compare("", before, after, sensitive, changes)
        }
        return changes
    }

    private fun compare(
        prefix: String,
        before: ObjectNode,
        after: ObjectNode,
        sensitive: Collection<String>,
        changes: MutableList<AuditChange>,
    ) {
        val names = (before.propertyNames() + after.propertyNames()).distinct()
        for (name in names.filterNot { same(before.get(it), after.get(it)) }) {
            val old: JsonNode? = before.get(name)
            val new: JsonNode? = after.get(name)
            val path = "$prefix/${escape(name)}"
            when {
                old is ObjectNode && new is ObjectNode && old !is AuditedObject && new !is AuditedObject &&
                    !AuditRedaction.isSecret(name, sensitive) -> {
                    compare(path, old, new, sensitive, changes)
                }

                isSecret(name, old, sensitive) || isSecret(name, new, sensitive) -> {
                    changes += AuditChange.secret(path)
                }

                new == null -> {
                    changes += AuditChange.removed(path, requireNotNull(old))
                }

                else -> {
                    changes += AuditChange.changed(path, old, new)
                }
            }
        }
    }

    private fun isSecret(
        name: String,
        value: JsonNode?,
        sensitive: Collection<String>,
    ): Boolean = AuditRedaction.isSecret(name, sensitive) || (value != null && containsSecret(value, sensitive))

    private fun containsSecret(
        node: JsonNode,
        sensitive: Collection<String>,
    ): Boolean =
        when {
            node is AuditedObject -> {
                false
            }

            node.isObject -> {
                node.properties().any { (name, value) ->
                    AuditRedaction.isSecret(name, sensitive) ||
                        containsSecret(value, sensitive)
                }
            }

            node.isArray -> {
                node.values().any { containsSecret(it, sensitive) }
            }

            else -> {
                false
            }
        }

    // Jackson's equality tells number types apart (an int 1 and a long 1 differ); a change set compares values, so equal
    // numbers of different types, such as 1 and 1.0, are the same value at any depth.
    private val SAME_VALUE =
        Comparator<JsonNode> { a, b ->
            val equal = a == b || (a.isNumber && b.isNumber && a.decimalValue().compareTo(b.decimalValue()) == 0)
            if (equal) 0 else 1
        }

    private fun same(
        old: JsonNode?,
        new: JsonNode?,
    ): Boolean = if (old == null || new == null) old == new else old.equals(SAME_VALUE, new)

    // RFC 6901: "~" is "~0" and "/" is "~1".
    private fun escape(name: String): String = name.replace("~", "~0").replace("/", "~1")
}
