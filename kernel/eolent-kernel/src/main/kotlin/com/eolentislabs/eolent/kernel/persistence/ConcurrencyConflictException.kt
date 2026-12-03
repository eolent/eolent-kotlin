package com.eolentislabs.eolent.kernel.persistence

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors

/**
 * A save lost a race: a row changed or was deleted after this unit of work read it, or a serializable transaction lost
 * against a concurrent one. It answers `412 Eolent.PreconditionFailed` like a stale `If-Match` (hub
 * `spec/api-conventions.md`): for an operation with a precondition that is the contract. An operation without one runs
 * its use case again from a fresh read instead (the data layer's retrying run), and answers `503` when the contention
 * does not end.
 */
public class ConcurrencyConflictException(
    detail: String = "The resource was changed by another request after it was read.",
    cause: Throwable? = null,
) : EolentException(PlatformErrors.PRECONDITION_FAILED, detail, cause)
