package com.eolentislabs.eolent.load

import com.fasterxml.jackson.annotation.JsonInclude
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * The report of a check (hub `spec/load.md` section 12.3): what was loaded, and whether the old and the new data agree.
 * It holds personal data: keep it where only the person who runs the load can read it, and out of version control.
 */
@Suppress("LongParameterList")
public class LoadReport internal constructor(
    /** `passed` or `failed`. */
    public val verdict: String,
    /** The tenant. */
    public val tenantId: UUID,
    /** The version of the application that was loaded into. */
    public val applicationVersion: String,
    /** The SHA-256 of the mapping file of the run. */
    public val mappingFingerprint: String,
    /** The SHA-256 of the mapping file of the check, when it is another one. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    public val checkedMappingFingerprint: String?,
    /** The old system, and when the run read it. */
    public val source: LoadReportSource,
    /** Whether the user of the source can write it; a load is better given one that only reads. */
    public val sourceUserCanWrite: Boolean,
    /** The counts of each entry. */
    public val counts: List<LoadReportCounts>,
    /** The checks, group by group. */
    public val sums: List<LoadReportSum>,
    /** The rows that were not loaded. */
    public val rejected: List<LoadReportRow>,
    /** The records that were loaded with a mark. */
    public val marked: List<LoadReportMark>,
    /** The rows that were merged into another. */
    public val merged: List<LoadReportMerged>,
    /** The records that were changed both here and in the old system. */
    public val conflicts: List<LoadReportConflict>,
    /** Everything else that is listed. */
    public val listed: List<LoadReportListed>,
    /** The values that rules changed. */
    public val changedValues: List<LoadChangedValue>,
    /** The records of the checked entities that no load made; the checks do not count them. */
    public val unloaded: List<LoadReportUnloaded>,
    /** Records side by side, old and new: for each entity the 20 with the smallest ids. */
    public val samples: List<LoadReportSample>,
    /** The entities that no check names: only their rows and numbers were compared. */
    public val notCompared: List<LoadReportNotCompared>,
) {
    /** The version of the shape of the report. */
    public val reportVersion: String = "1"

    /**
     * What the verdict rests on that the check cannot see: the new data is read in many statements, so it is one state
     * only when nothing was written meanwhile. Every report says it.
     */
    public val holdsIf: String =
        "The new data was read in many statements: this result holds only if nobody wrote in the application while the check ran."

    /** Always true: the report names old rows and shows values of records. */
    public val personalData: Boolean = true

    /** The report as the JSON file holds it. */
    public fun toJson(): String = MAPPER.writeValueAsString(this)

    /** Without any value or identifier of an old record. */
    override fun toString(): String = "load report: $verdict"

    private companion object {
        val MAPPER: JsonMapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()
    }
}

/** The old system of a report. */
public data class LoadReportSource(
    val name: String,
    val readAt: Instant,
)

/**
 * The counts of one entry; [read] is the sum of the counts before [goneAbsent]. The last two count records that are
 * still here, or that the run deleted, whose old row is gone: not there any more, or there and left out by the entry.
 */
public data class LoadReportCounts(
    val entity: String,
    val table: String,
    val read: Int,
    val created: Int,
    val updated: Int,
    val unchanged: Int,
    val kept: Int,
    val merged: Int,
    val rejected: Int,
    val leftOut: Int,
    val deleted: Int,
    val erased: Int,
    val goneAbsent: Int,
    val goneLeftOut: Int,
)

/**
 * One group of one check. The numbers are decimals written as text; the difference is new minus old. [merged] is the
 * part of the difference that comes from merged rows: the old amounts of rows that have no record of their own, with a
 * minus.
 */
public data class LoadReportSum(
    val check: String,
    val group: String?,
    val source: String,
    val target: String,
    val difference: String,
    val accepted: Boolean,
    val reason: String?,
    val expected: String?,
    val merged: String = "0",
)

/** A row that was not loaded. */
public data class LoadReportRow(
    val entity: String,
    val legacyId: String,
    val field: String?,
    val code: String,
    val accepted: Boolean,
    val reason: String?,
)

/** A mark on a loaded record. */
public data class LoadReportMark(
    val entity: String,
    val legacyId: String,
    val id: UUID,
    val field: String,
    val code: String,
)

/** A row merged into the one that survived. */
public data class LoadReportMerged(
    val entity: String,
    val legacyId: String,
    val into: String,
)

/** A record changed here and in the old system. */
public data class LoadReportConflict(
    val entity: String,
    val legacyId: String,
    val accepted: Boolean,
    val reason: String?,
)

/** Another thing the run or the check lists. */
public data class LoadReportListed(
    val entity: String,
    val legacyId: String,
    val code: String,
    /** The field, where it is of one value, as for `value-differs`. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val field: String? = null,
)

/** Records of an entity that no load made. */
public data class LoadReportUnloaded(
    val entity: String,
    val count: Int,
)

/**
 * An entity that no check names: [summed] are the fields of its `sum:` comparisons, [values] those whose values were
 * compared record by record, [uncompared] those that were not compared at all.
 */
public data class LoadReportNotCompared(
    val entity: String,
    val summed: List<String>,
    val values: List<String> = emptyList(),
    val uncompared: List<String> = emptyList(),
)

/** One record side by side. */
public data class LoadReportSample(
    val entity: String,
    val legacyId: String,
    val id: UUID,
    val old: Map<String, String?>,
    val new: Map<String, String?>,
)
