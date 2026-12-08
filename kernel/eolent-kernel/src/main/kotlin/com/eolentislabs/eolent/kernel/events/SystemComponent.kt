package com.eolentislabs.eolent.kernel.events

/**
 * The part of the system that acts in the current scope, when the actor is `system`: a job run, an incoming webhook's
 * handler. Audit entries written in its scope carry [extensions] on their `system` actor (hub `spec/audit.md` section 3,
 * `spec/jobs.md` section 7: `x-component` naming the job, `x-jobRun` the run).
 */
public class SystemComponent(
    /** The `x-component` value: a job's name, `incoming-webhook:<endpoint>`. */
    public val name: String,
    extra: Map<String, String> = emptyMap(),
) {
    /** The `x-` properties of the actor, `x-component` included. */
    public val extensions: Map<String, String> = mapOf(COMPONENT to name) + extra

    init {
        require(name.isNotBlank()) { "A system component has a name." }
        require(extra.keys.all { it.startsWith("x-") && it.length > 2 && it != COMPONENT }) {
            "A system component adds only x- properties other than $COMPONENT: ${extra.keys}."
        }
    }

    public companion object {
        public const val COMPONENT: String = "x-component"
        private val CURRENT: ScopedValue<SystemComponent> = ScopedValue.newInstance()

        /** The component of this scope, or null. */
        public val current: SystemComponent? get() = if (CURRENT.isBound) CURRENT.get() else null

        /** Runs [block] with [component] as this scope's acting component. */
        public fun <T> run(
            component: SystemComponent,
            block: () -> T,
        ): T = ScopedValue.where(CURRENT, component).call<T, RuntimeException> { block() }
    }
}
