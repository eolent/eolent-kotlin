package com.eolentislabs.eolent.kernel.audit

/**
 * Which properties are secret (hub `spec/audit.md` section 5, `spec/events.md` section 4): names that end in a secret
 * word, compared without case, and the names an entity lists in `sensitiveProperties`.
 *
 * The audit log redacts [isSecret], which adds `hash` to the specification's words (the specification allows more), so a
 * stored password hash, which can be attacked offline, is never recorded. Events refuse exactly [isSpecSecret], so an
 * event may still carry a property such as `contentHash`.
 */
public object AuditRedaction {
    private val SPEC_SUFFIXES = listOf("password", "secret", "token", "apikey", "privatekey")
    private val OWN_SUFFIXES = listOf("hash")

    /** True when the audit log records the property [name] as redacted. */
    public fun isSecret(
        name: String,
        sensitive: Collection<String>,
    ): Boolean = isSpecSecret(name, sensitive) || OWN_SUFFIXES.any { name.endsWith(it, ignoreCase = true) }

    /** The rule of the specification alone: what an event's data must not contain. */
    public fun isSpecSecret(
        name: String,
        sensitive: Collection<String>,
    ): Boolean =
        SPEC_SUFFIXES.any { name.endsWith(it, ignoreCase = true) } ||
            sensitive.any { it.equals(name, ignoreCase = true) }
}
