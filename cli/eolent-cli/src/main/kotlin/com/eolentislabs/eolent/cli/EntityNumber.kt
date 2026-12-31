package com.eolentislabs.eolent.cli

/** `--number <Field>`: a new record takes the next number of a gap-free series of its tenant (hub ADR 0056). */
internal object EntityNumber {
    private const val LENGTH = 32

    /** [fields] with the number as their first one, or why it cannot be given; [fields] as they are without `--number`. */
    fun add(
        fields: List<EntityField>,
        args: Args,
        lookup: Boolean,
    ): Pair<List<EntityField>, String?> {
        val named = args.option("number") ?: return fields to null
        refusal(args, lookup)?.let { return fields to it }
        val (field, problem) = EntityField.parse("$named:string:required:$LENGTH")
        if (field == null) return fields to problem
        fields.firstOrNull { it.name.equals(field.name, ignoreCase = true) }?.let {
            return fields to "--number $named is the number itself, which the series fills: remove the --field ${it.name}"
        }
        return listOf(field.copy(server = true, numbered = true)) + fields to null
    }

    private fun refusal(
        args: Args,
        lookup: Boolean,
    ): String? =
        when {
            lookup -> "a lookup's rows have codes, not numbers: leave out --number"
            args.flag("no-create") -> "--number with --no-create: the series numbers a record that is created, so leave one out"
            else -> null
        }
}
