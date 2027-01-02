package com.eolentislabs.eolent.files.application

import com.eolentislabs.eolent.files.contracts.RecordFileService
import com.eolentislabs.eolent.kernel.loading.LoadFileAdder
import com.eolentislabs.eolent.kernel.outbox.Outbox
import java.io.InputStream
import java.util.UUID

/** The old files of a load (hub `spec/load.md` section 11.2), added like any file of a record. */
public class RecordLoadFiles(
    private val files: RecordFileService,
    private val owners: () -> List<RecordWithFiles>,
) : LoadFileAdder {
    override fun takes(entity: String): Boolean = owners().any { it.ownerType == entity }

    override fun add(
        entity: String,
        recordId: UUID,
        name: String,
        content: InputStream,
        outbox: Outbox,
    ): UUID = files.add(FileOwner(entity, recordId.toString()), FileUpload(name, content), outbox).id
}
