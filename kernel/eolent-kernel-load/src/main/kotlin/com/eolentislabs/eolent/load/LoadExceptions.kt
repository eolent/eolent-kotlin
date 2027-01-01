package com.eolentislabs.eolent.load

/**
 * The load is refused as a whole: the mapping, the model, the key, the tenant or the source does not allow it. No message
 * of it holds a value of a record.
 */
public class LoadRefusedException private constructor(
    message: String,
    /** Every problem found. */
    public val problems: List<String>,
) : RuntimeException(message) {
    public constructor(message: String) : this(message, emptyList())

    internal constructor(problems: List<String>) : this("The load is refused: " + problems.joinToString("; ") + ".", problems)
}

/**
 * A run stopped. What the batches before committed stays, and the same request goes on. The message names what failed by
 * its type or the database's code only: an error of a database can repeat values, so neither its message nor the
 * exception itself is kept (hub `spec/load.md` section 13).
 */
public class LoadFailedException(
    message: String,
) : RuntimeException(message) {
    /** Where it was thrown, without any message; a command shows it with `--verbose` only. */
    public var trace: String? = null
        internal set
}

// The writer left the row out: nothing is wrong with it, there is nothing to write (hub `spec/load.md` section 5.4).
internal class LeftOutException(
    val code: String,
) : RuntimeException(code)

internal object Codes {
    const val INVALID = "Eolent.Validation.Invalid"
    const val REQUIRED = "Eolent.Validation.Required"
    const val DUPLICATE = "Eolent.Validation.Duplicate"
    const val UNKNOWN_VALUE = "Eolent.Validation.UnknownValue"

    // The reference names an old row whose record was erased here: the mapping is right, and there is nothing to point to.
    const val REFERENCE_ERASED = "Eolent.Load.ReferenceErased"
}
