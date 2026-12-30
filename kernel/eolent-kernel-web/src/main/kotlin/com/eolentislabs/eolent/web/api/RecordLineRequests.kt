package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.lines.LineLimit
import com.eolentislabs.eolent.kernel.lines.RecordLines

/** The `lines` of the body of a create or an update (hub `spec/lines.md` section 3). */
public object RecordLineRequests {
    private const val LINES = "lines"

    /**
     * The lines of [body]: null when the body says nothing about them (and, with [nullIsNone], when it says `null`: a
     * create). An element that is not an object is null in the answer and has its item. A value that is not an array, and
     * an array over [limit], give an empty list and their item. The items go to [errors], with those of the rest of the
     * request: the caller refuses the request when there is any, before it uses the lines.
     */
    public fun read(
        body: Map<String, Any?>,
        limit: LineLimit,
        nullIsNone: Boolean,
        errors: MutableList<ValidationItem>,
    ): List<Map<String, Any?>?>? {
        if (LINES !in body) return null
        val value = body[LINES]
        if (value == null && nullIsNone) return null
        if (value !is List<*>) {
            errors += invalid("/$LINES")
            return emptyList()
        }
        if (value.size > limit.maxPerRecord) {
            errors += limit.overLimit()
            return emptyList()
        }
        return value.mapIndexed { index, element ->
            val line = (element as? Map<*, *>)?.entries?.associate { (name, of) -> name.toString() to of }
            if (line == null) errors += invalid(RecordLines.pointerOf(index))
            line
        }
    }

    private fun invalid(pointer: String) = ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer))
}
