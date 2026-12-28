package com.eolentislabs.eolent.kernel.errors

/** The HTTP status ranges and the module statuses of hub `spec/error-format.md` section 2. */
internal object HttpStatuses {
    const val CLIENT_ERROR_FIRST: Int = 400
    const val CLIENT_ERROR_LAST: Int = 499
    const val SERVER_ERROR_FIRST: Int = 500
    const val SERVER_ERROR_LAST: Int = 599
    const val BAD_REQUEST: Int = 400
    const val FORBIDDEN: Int = 403
    const val CONFLICT: Int = 409
    const val UNPROCESSABLE_CONTENT: Int = 422

    /** The statuses a module code may have: `400` (a validation item), `403` and `422` (business rules), `409` (a conflict). */
    val MODULE_CODES: Set<Int> = setOf(BAD_REQUEST, FORBIDDEN, CONFLICT, UNPROCESSABLE_CONTENT)

    val CLIENT_ERRORS: IntRange = CLIENT_ERROR_FIRST..CLIENT_ERROR_LAST
    val SERVER_ERRORS: IntRange = SERVER_ERROR_FIRST..SERVER_ERROR_LAST
    val ERRORS: IntRange = CLIENT_ERROR_FIRST..SERVER_ERROR_LAST
}
