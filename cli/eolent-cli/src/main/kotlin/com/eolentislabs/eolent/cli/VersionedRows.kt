package com.eolentislabs.eolent.cli

/**
 * What the row of a soft-deletable entity says so that a delete and a restore give it a new version (hub
 * `spec/many-rows.md` section 4): the same text in `entity add` (its template), `entity soft-delete` and `bulk add`.
 */
internal object VersionedRows {
    const val IMPORT = "import com.eolentislabs.eolent.kernel.persistence.VersionedRecord\n"

    /** The end of the row class's supertypes, the opening brace and the two members. */
    val DECLARATION =
        """
        |    SoftDeletable,
        |    VersionedRecord {
        |    override val recordVersion: String get() = etag
        |
        |    // A delete and a restore give the row a new version, which the operations over many records answer (hub
        |    // spec/many-rows.md).
        |    override fun newRecordVersion() {
        |        etag = UUID.randomUUID().toString()
        |    }
        |
        |
        """.trimMargin()

    /** For the store of an entity written before rows said this: `bulk add` changes it, once. */
    fun edit(file: String): FileEdit =
        FileEdit(
            file,
            "a delete and a restore move the row's version",
            marker = "VersionedRecord",
            steps =
                listOf(
                    FileEdit.Step(
                        "import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException\n",
                        "import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException\n$IMPORT",
                        what = "the imports",
                    ),
                    FileEdit.Step("    SoftDeletable {\n", DECLARATION, what = "the row class"),
                ),
        )
}
