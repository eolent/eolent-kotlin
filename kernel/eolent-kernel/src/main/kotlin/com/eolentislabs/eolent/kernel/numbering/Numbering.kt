package com.eolentislabs.eolent.kernel.numbering

/**
 * An entity that gets a number from a gap-free sequence when it is saved (an invoice number, an order number). The data
 * layer takes the next counter of [numberSequenceKey] inside the transaction that saves the entity and calls
 * [assignNumber]. If the save fails the counter is not used, so the sequence has no gaps from failed saves.
 */
public interface RequiresNumber {
    /**
     * The key of the sequence the number comes from, for example `invoicing.invoice:<organisationId>:2026`: a module
     * puts into the key everything that makes a separate series (the issuer, the document type, the year when the series
     * restarts every year). Not null while the entity waits for a number. The sequence must exist ([SequenceAdmin.ensure]).
     */
    public val numberSequenceKey: String?

    /**
     * Receives the counter: the entity builds its number from it (padding, year and prefix are the module's choice) and
     * sets [numberSequenceKey] to null. Called inside the transaction of the save, once per attempt.
     */
    public fun assignNumber(counter: Long)
}

/**
 * Creates and inspects the sequences of the current tenant. A module creates its sequences when what owns them is
 * created (an organisation gets its invoice series), in the same unit of work. Calls block; they run on virtual threads.
 */
public interface SequenceAdmin {
    /**
     * Creates the sequence [key] if it does not exist; the first counter it hands out is [first]. Does nothing, and does
     * not change the counter, when it exists, so two requests that create the same sequence at once both succeed.
     */
    public fun ensure(
        key: String,
        first: Long = 1,
    )

    /** The counter handed out last, or null when the sequence does not exist or has handed out none. Informational only. */
    public fun last(key: String): Long?

    /**
     * Makes the sequence [key] hand out only counters after [last], creating it when it does not exist; a sequence that is
     * further on stays as it is, never lowered. The load of old data does this for the numbers of the old records (hub
     * `spec/load.md` section 9.5).
     *
     * @throws UnsupportedOperationException this store cannot do it.
     */
    public fun raise(
        key: String,
        last: Long,
    ): Unit = throw UnsupportedOperationException("This store cannot raise a sequence.")
}

/** The rules of sequence keys. */
public object SequenceKeys {
    public const val MAX_KEY_LENGTH: Int = 200

    /**
     * A key is lowercase letters, digits and `. : _ / -`, at most [MAX_KEY_LENGTH] characters. Keys compare exactly alike
     * on every database: a key that could differ only by case or by trailing spaces would be one series on a database
     * that ignores them and two on another.
     */
    public fun isValid(key: String): Boolean =
        key.length in 1..MAX_KEY_LENGTH && key.all { it in 'a'..'z' || it in '0'..'9' || it in ".:_/-" }

    /**
     * Throws [IllegalArgumentException] when [key] is not valid. A sequence key is built by module code, not taken from a
     * request, so a bad one is a programming error; input from a request is refused with `400 Eolent.Validation` instead.
     */
    public fun requireValid(key: String) {
        require(
            isValid(key),
        ) { "\"$key\" is not a sequence key: 1 to $MAX_KEY_LENGTH characters, lowercase letters, digits and . : _ / - only." }
    }
}
