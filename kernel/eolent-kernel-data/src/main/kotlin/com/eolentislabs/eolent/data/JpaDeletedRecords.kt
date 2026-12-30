package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.persistence.DeletedRecords
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.VersionedRecord
import jakarta.persistence.EntityManager
import java.util.UUID

/** [DeletedRecords] over the rows of the [SoftDeleteTarget]s, found through the tenant and the owner filters. */
public class JpaDeletedRecords(
    private val em: EntityManager,
    private val unitOfWork: () -> UnitOfWork,
    private val targets: () -> List<SoftDeleteTarget<*>>,
) : DeletedRecords {
    override fun versionOf(
        module: String,
        entity: String,
        id: String,
    ): String? = unitOfWork().run { _ -> find(module, entity, id)?.recordVersion }

    override fun requireVersion(
        module: String,
        entity: String,
        id: String,
        version: String,
    ) {
        val current = unitOfWork().run { _ -> find(module, entity, id)?.recordVersion } ?: throw NotFoundException()
        if (current != version) throw PlatformException(PlatformErrors.PRECONDITION_FAILED)
    }

    private fun find(
        module: String,
        entity: String,
        id: String,
    ): VersionedRecord? {
        val target =
            checkNotNull(targets().firstOrNull { it.module == module && it.entity == entity }) {
                "The entity $entity of the module $module has no SoftDeleteTarget."
            }
        val key = runCatching { UUID.fromString(id) }.getOrNull() ?: return null
        val row = SoftDeleteViews.including(em) { em.find(target.type, key) } ?: return null
        if (!row.deletion.isDeleted) return null
        return checkNotNull(row as? VersionedRecord) {
            "${row.javaClass.simpleName} is deleted and restored in bulk and must implement VersionedRecord."
        }
    }
}
