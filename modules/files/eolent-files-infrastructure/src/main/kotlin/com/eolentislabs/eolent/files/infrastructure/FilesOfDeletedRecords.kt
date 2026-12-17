package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.RecordFiles
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler

/**
 * Removes the files of a record when the record is deleted through the unit of work (spec/files.md section 4): their
 * rows go in the same unit of work, each with its delete entry, and their content after the keep time.
 */
public class FilesOfDeletedRecords(
    private val records: List<RecordWithFiles>,
    private val files: () -> RecordFiles,
) : DeletionHandler {
    override fun deleted(
        deleted: List<Any>,
        outbox: Outbox,
    ) {
        for (entity in deleted) {
            val record = records.firstOrNull { it.entityType.isInstance(entity) } ?: continue
            files().removeAll(FileOwner(record.ownerType, record.idOf(entity).toString()), outbox)
        }
    }
}
