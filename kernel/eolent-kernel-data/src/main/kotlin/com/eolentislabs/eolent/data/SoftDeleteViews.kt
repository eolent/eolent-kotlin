package com.eolentislabs.eolent.data

import jakarta.persistence.EntityManager
import org.hibernate.Session

/**
 * The one way to read deleted rows (hub ADR 0039 rule R1): the soft delete filter is switched off for the block only, and
 * on again after it, also when the block throws. The tenant and the owner filters stay on. Only the restore, the list of
 * deleted records, the purge and the purge job use it; a silent "include deleted" default does not exist.
 */
public object SoftDeleteViews {
    /** Runs [block] on [em] with deleted rows of soft-deletable entities visible. */
    public fun <T> including(
        em: EntityManager,
        block: () -> T,
    ): T {
        val session = em.unwrap(Session::class.java)
        val wasOn = session.getEnabledFilter(SoftDeleteFilters.NAME) != null
        if (wasOn) session.disableFilter(SoftDeleteFilters.NAME)
        try {
            return block()
        } finally {
            if (wasOn) session.enableFilter(SoftDeleteFilters.NAME)
        }
    }
}
