package com.eolentislabs.eolent.data

import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import org.hibernate.annotations.FilterDef
import java.time.Instant
import java.util.UUID

/** The name of the filter that leaves deleted rows out of every statement on a soft-deletable entity. */
public object SoftDeleteFilters {
    public const val NAME: String = "eolentSoftDelete"
}

/**
 * What an entity whose manifest sets `softDelete: true` implements (hub ADR 0039, `spec/soft-delete.md`): the three
 * values live in an embedded [SoftDeletion], so an entity keeps its own base class (tenant, person-owned or
 * department-owned all combine with it). The class also carries `@Filter(name = SoftDeleteFilters.NAME)`:
 *
 * ```
 * @Entity @Table(name = "note") @Filter(name = SoftDeleteFilters.NAME)
 * open class NoteRow(...) : TenantScopedEntity(), SoftDeletable {
 *     @field:Embedded override var deletion: SoftDeletion = SoftDeletion()
 * }
 * ```
 *
 * A delete the module writes with `em.remove(row)` then keeps the row and sets the flag (see [SoftDeleteListener]); a
 * read never sees a deleted row (the filter), unless the code asks with [SoftDeleteViews.including].
 */
public interface SoftDeletable {
    public var deletion: SoftDeletion
}

/**
 * The columns `is_deleted` (not null, false), `deleted_at` and `deleted_by` of a soft-deletable entity's table. A
 * client never writes them; a deleted row's `deleted_by` is the caller, null for a deletion by the system.
 *
 * The filter's definition has no parameter, so a statement of the entity simply adds `is_deleted = false`, which is
 * valid on PostgreSQL (`boolean`) and on MySQL (`bit(1)`). Hibernate reads a `@FilterDef` only from the classes of the
 * persistence unit, and an embeddable is not one unless it is listed, so [SoftDeleteManagedTypes] adds this class.
 */
@FilterDef(
    name = SoftDeleteFilters.NAME,
    defaultCondition = "is_deleted = false",
    autoEnabled = true,
    applyToLoadByKey = true,
)
@Embeddable
public open class SoftDeletion(
    @field:Column(name = "is_deleted", nullable = false) public open var isDeleted: Boolean = false,
    @field:Column(name = "deleted_at") public open var deletedAt: Instant? = null,
    @field:Column(name = "deleted_by") public open var deletedBy: UUID? = null,
)
