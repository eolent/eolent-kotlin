package com.eolentislabs.eolent.kernel.persistence

/**
 * What a list asks of one value of its rows: one of [anyOf] (empty for no such condition), and the bounds given. A store
 * applies every part that is set, so a filter with a bound leaves out the rows that have no value.
 */
public data class ValueFilter<T : Any>(
    val anyOf: List<T> = emptyList(),
    val gte: T? = null,
    val gt: T? = null,
    val lte: T? = null,
    val lt: T? = null,
)
