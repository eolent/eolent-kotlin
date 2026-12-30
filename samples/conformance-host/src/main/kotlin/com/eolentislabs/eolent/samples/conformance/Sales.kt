package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.OwnedFilters
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.data.RecordLineQueries
import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteFilters
import com.eolentislabs.eolent.data.SoftDeleteOperations
import com.eolentislabs.eolent.data.SoftDeleteRetention
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeleteViews
import com.eolentislabs.eolent.data.SoftDeletion
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.lines.LineLimit
import com.eolentislabs.eolent.kernel.lines.LineSet
import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.lines.RecordLine
import com.eolentislabs.eolent.kernel.lines.RecordLines
import com.eolentislabs.eolent.kernel.lines.RecordWithLines
import com.eolentislabs.eolent.kernel.numbering.RequiresNumber
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.HistoryQuery
import com.eolentislabs.eolent.web.api.HistoryReference
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.RecordHistory
import com.eolentislabs.eolent.web.api.RecordHistoryEndpoints
import com.eolentislabs.eolent.web.api.RecordHistoryPage
import com.eolentislabs.eolent.web.api.RecordLineRequests
import com.eolentislabs.eolent.web.api.SoftDeleteEndpoints
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.persistence.Version
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.hibernate.annotations.Filter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

// The entities of the conformance category "lines" (hub spec/lines.md): an order with soft delete and a number without
// gaps, a quote that is deleted for good and a visit that belongs to the person who made it, each with lines. A record
// and its lines are saved in one request and one unit of work. The server computes the amounts, with the same function
// for the preview as for the save. The kernel does the rest: it moves the record's version when a line changes, locks
// the record, hides the lines of a record the caller does not see (through RecordLineQueries) and removes them with a
// record that goes for good.

/** A record with lines, as an item of its list: without the lines. */
data class SalesItem(
    val id: UUID,
    val title: String,
    val note: String?,
    /** Sensitive in the manifest: the audit log and a history record it as redacted. */
    val accountNumber: String?,
    /** A linked record, so that a history can give its name. */
    val widgetId: UUID?,
    val total: BigDecimal,
    val number: Long?,
    val ownerUserId: UUID?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant? = null,
    val deletedBy: UUID? = null,
)

/** A line of a record, as the record carries it. */
data class SalesLineView(
    val id: UUID,
    val description: String,
    val code: String?,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val amount: BigDecimal,
)

/** One record with its lines. */
data class SalesRecordView(
    val id: UUID,
    val title: String,
    val note: String?,
    /** Sensitive in the manifest: the audit log and a history record it as redacted. */
    val accountNumber: String?,
    /** A linked record, so that a history can give its name. */
    val widgetId: UUID?,
    val total: BigDecimal,
    val number: Long?,
    val ownerUserId: UUID?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant? = null,
    val deletedBy: UUID? = null,
    val lines: List<SalesLineView>,
)

/** An item of a list of lines: the line with the id of its record. */
sealed interface SalesLineItem {
    val id: UUID
}

data class OrderLineItem(
    override val id: UUID,
    val orderId: UUID,
    val description: String,
    val code: String?,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val amount: BigDecimal,
) : SalesLineItem

data class QuoteLineItem(
    override val id: UUID,
    val quoteId: UUID,
    val description: String,
    val code: String?,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val amount: BigDecimal,
) : SalesLineItem

data class VisitLineItem(
    override val id: UUID,
    val visitId: UUID,
    val description: String,
    val code: String?,
    val quantity: BigDecimal,
    val unitPrice: BigDecimal,
    val amount: BigDecimal,
) : SalesLineItem

/** The amount a save would store for a line; null while it cannot be computed. */
data class SalesPreviewLine(
    val amount: BigDecimal?,
)

/** The amounts a save would store. */
data class SalesPreview(
    val total: BigDecimal,
    val lines: List<SalesPreviewLine>,
)

/** The values the three records have in common. */
@Embeddable
open class SalesValues(
    @field:Column(nullable = false, length = MAX_TITLE) open var title: String = "",
    @field:Column(length = MAX_NOTE) open var note: String? = null,
    @field:Column(nullable = false, precision = 24, scale = SCALE) open var total: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
    @field:Column(name = "account_number", length = MAX_ACCOUNT) open var accountNumber: String? = null,
    @field:Column(name = "widget_id") open var widgetId: UUID? = null,
)

/** A record with lines, as it is stored. */
interface SalesRecord : RecordWithLines {
    val id: UUID
    var values: SalesValues

    // A change of the lines is a change of the record: a new version, the one its ETag is made of.
    override fun linesChanged() {
        values.etag = UUID.randomUUID().toString()
    }
}

/** An order: deleted by a flag, and numbered without gaps when it is saved. */
@Entity
@Table(name = "sales_order")
@Filter(name = SoftDeleteFilters.NAME)
open class OrderRow(
    @field:Id override var id: UUID = UUID(0, 0),
    @field:Embedded override var values: SalesValues = SalesValues(),
) : TenantScopedEntity(),
    SalesRecord,
    SoftDeletable,
    RequiresNumber {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    // Nullable: the row is inserted before the unit of work gives it its number, in the same transaction.
    @field:Column(name = "serial_no")
    open var number: Long? = null

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()

    @get:Transient
    override val numberSequenceKey: String? get() = if (number == null) ORDER_SERIES else null

    override fun assignNumber(counter: Long) {
        number = counter
    }
}

/** A quote: deleted for good, with its lines. */
@Entity
@Table(name = "sales_quote")
open class QuoteRow(
    @field:Id override var id: UUID = UUID(0, 0),
    @field:Embedded override var values: SalesValues = SalesValues(),
) : TenantScopedEntity(),
    SalesRecord {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

/** A visit: of the person who made it (hub spec/record-access.md). */
@Entity
@Table(name = "sales_visit")
@Filter(
    name = OwnedFilters.PERSON,
    condition = "(:system = true or 'Sales.Visits.ReadAll' in (:held) or owner_user_id = :userId)",
)
open class VisitRow(
    @field:Id override var id: UUID = UUID(0, 0),
    @field:Embedded override var values: SalesValues = SalesValues(),
) : PersonOwnedEntity(),
    SalesRecord {
    override val writeAllPermission: String get() = "Sales.Visits.WriteAll"

    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0
}

/**
 * A line as it is stored. The amount is the server's. The code has no unique index: it is unique among the lines of one
 * record, judged on the set a save leaves, and a database would refuse a swap of two codes.
 */
@MappedSuperclass
abstract class SalesLineRow :
    TenantScopedEntity(),
    RecordLine {
    @field:Id override var id: UUID = UUID(0, 0)

    @field:Column(name = "record_id", nullable = false)
    override var recordId: UUID = UUID(0, 0)

    @field:Column(nullable = false)
    override var position: Int = 0

    @field:Column(nullable = false, length = MAX_DESCRIPTION)
    open var description: String = ""

    @field:Column(length = MAX_LINE_CODE)
    open var code: String? = null

    @field:Column(nullable = false, precision = 19, scale = SCALE)
    open var quantity: BigDecimal = BigDecimal.ZERO

    @field:Column(name = "unit_price", nullable = false, precision = 19, scale = SCALE)
    open var unitPrice: BigDecimal = BigDecimal.ZERO

    @field:Column(nullable = false, precision = 19, scale = SCALE)
    open var amount: BigDecimal = BigDecimal.ZERO
}

@Entity
@Table(name = "sales_order_line")
@LinesOf(OrderRow::class, module = MODULE, entity = "OrderLine")
open class OrderLineRow : SalesLineRow()

@Entity
@Table(name = "sales_quote_line")
@LinesOf(QuoteRow::class, module = MODULE, entity = "QuoteLine")
open class QuoteLineRow : SalesLineRow()

@Entity
@Table(name = "sales_visit_line")
@LinesOf(VisitRow::class, module = MODULE, entity = "VisitLine")
open class VisitLineRow : SalesLineRow()

/** One kind of record with lines: what differs between orders, quotes and visits. */
class SalesKind<R : SalesRecord, L : SalesLineRow>(
    val entity: String,
    val plural: String,
    val record: Class<R>,
    val line: Class<L>,
    val newRecord: (UUID, SalesValues) -> R,
    val newLine: () -> L,
    val item: (L) -> SalesLineItem,
) {
    val path: String = "/api/v1/${plural.lowercase()}"
    val lineEntity: String = entity + "Line"
}

private val ORDERS =
    SalesKind("Order", "Orders", OrderRow::class.java, OrderLineRow::class.java, ::OrderRow, ::OrderLineRow) {
        OrderLineItem(it.id, it.recordId, it.description, it.code, it.quantity, it.unitPrice, it.amount)
    }

private val QUOTES =
    SalesKind("Quote", "Quotes", QuoteRow::class.java, QuoteLineRow::class.java, ::QuoteRow, ::QuoteLineRow) {
        QuoteLineItem(it.id, it.recordId, it.description, it.code, it.quantity, it.unitPrice, it.amount)
    }

private val VISITS =
    SalesKind("Visit", "Visits", VisitRow::class.java, VisitLineRow::class.java, ::VisitRow, ::VisitLineRow) {
        VisitLineItem(it.id, it.recordId, it.description, it.code, it.quantity, it.unitPrice, it.amount)
    }

private const val MAX_TITLE = 200
private const val MAX_NOTE = 2000
private const val MAX_ACCOUNT = 40
private const val MAX_DESCRIPTION = 200
private const val MAX_LINE_CODE = 40
private const val SCALE = 4
private const val AMOUNT_SCALE = 2
private const val CREATED = 201
private const val NO_CONTENT = 204
private const val MODULE = "sales"
private const val ORDER_SERIES = "sales.orders"
private const val ORDER_ID = "orderId"
private const val QUOTE_ID = "quoteId"
private const val VISIT_ID = "visitId"
private const val RESTORE = "Sales.Orders.Restore"
private const val PURGE = "Sales.Orders.Purge"
private val MOST = BigDecimal("1000000")
private val SENSITIVE = listOf("accountNumber")
private const val WIDGET_ID = "widgetId"

/** A line of a request. */
private class LineInput(
    val id: String?,
    val description: String?,
    val code: String?,
    val quantity: BigDecimal?,
    val unitPrice: BigDecimal?,
)

/** The computing of amounts and totals, for the save and the preview alike. */
private object Amounts {
    fun inRange(value: BigDecimal): Boolean = value.signum() >= 0 && value <= MOST

    /** The amount of a line, or null while it cannot be computed. */
    fun of(
        quantity: BigDecimal?,
        unitPrice: BigDecimal?,
    ): BigDecimal? {
        val computable = listOf(quantity, unitPrice).all { it != null && inRange(it) }
        return if (computable) quantity!!.multiply(unitPrice).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP) else null
    }

    fun total(amounts: List<BigDecimal?>): BigDecimal = amounts.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add)
}

/** Reads the properties of one object of a body, with the items of what has the wrong type. */
private class Reader(
    private val source: Map<String, Any?>,
    private val pointer: String,
    private val errors: MutableList<ValidationItem>,
) {
    fun text(name: String): String? {
        val value = source[name]
        if (value != null && value !is String) add(PlatformErrors.Items.INVALID, name)
        return value as? String
    }

    fun number(name: String): BigDecimal? {
        val value = source[name]
        if (value != null && value !is Number) add(PlatformErrors.Items.INVALID, name)
        return (value as? Number)?.let { BigDecimal(it.toString()) }
    }

    fun add(
        code: ErrorCode,
        name: String,
    ) {
        errors += ValidationItem(code, ProblemLocation.Pointer("$pointer/$name"))
    }
}

/** A request's lines as they are read, one for each element; null for one that could not be read. */
private fun readLines(
    body: Map<String, Any?>,
    limit: LineLimit,
    nullIsNone: Boolean,
    errors: MutableList<ValidationItem>,
): List<LineInput?>? =
    RecordLineRequests.read(body, limit, nullIsNone, errors)?.mapIndexed { index, source ->
        source?.let {
            val wrong = errors.size
            val reader = Reader(it, RecordLines.pointerOf(index), errors)
            val line =
                LineInput(
                    reader.text("id"),
                    reader.text("description"),
                    reader.text("code")?.takeIf(String::isNotEmpty),
                    reader.number("quantity"),
                    reader.number("unitPrice"),
                )
            line.takeIf { errors.size == wrong }
        }
    }

// What a save requires of a line; a preview requires nothing.
private fun validate(
    line: LineInput,
    index: Int,
    errors: MutableList<ValidationItem>,
) {
    val reader = Reader(emptyMap(), RecordLines.pointerOf(index), errors)
    when {
        line.description.isNullOrBlank() -> reader.add(PlatformErrors.Items.REQUIRED, "description")
        line.description.length > MAX_DESCRIPTION -> reader.add(PlatformErrors.Items.TOO_LONG, "description")
    }
    if ((line.code?.length ?: 0) > MAX_LINE_CODE) reader.add(PlatformErrors.Items.TOO_LONG, "code")
    for ((name, value) in listOf("quantity" to line.quantity, "unitPrice" to line.unitPrice)) {
        when {
            value == null -> reader.add(PlatformErrors.Items.REQUIRED, name)
            !Amounts.inRange(value) -> reader.add(PlatformErrors.Items.OUT_OF_RANGE, name)
            value.stripTrailingZeros().scale() > SCALE -> reader.add(PlatformErrors.Items.INVALID, name)
        }
    }
}

/** What a request says of a record itself. */
private class RecordInput(
    val title: String?,
    val note: String?,
    val accountNumber: String?,
    val widgetId: UUID?,
)

// The record's values after the request: what a change does not name stays.
private fun readRecord(
    body: Map<String, Any?>,
    current: SalesValues?,
    errors: MutableList<ValidationItem>,
): RecordInput {
    val reader = Reader(body, "", errors)
    val wrong = errors.size
    val title = if (current != null && "title" !in body) current.title else reader.text("title")
    val note = if (current != null && "note" !in body) current.note else reader.text("note")
    val account = if (current != null && "accountNumber" !in body) current.accountNumber else reader.text("accountNumber")
    val widget = if (current != null && WIDGET_ID !in body) current.widgetId else readWidgetId(reader)
    if (errors.size == wrong) checkLengths(reader, title, note, account)
    return RecordInput(title, note, account, widget)
}

private fun checkLengths(
    reader: Reader,
    title: String?,
    note: String?,
    account: String?,
) {
    when {
        title.isNullOrBlank() -> reader.add(PlatformErrors.Items.REQUIRED, "title")
        title.length > MAX_TITLE -> reader.add(PlatformErrors.Items.TOO_LONG, "title")
    }
    if ((note?.length ?: 0) > MAX_NOTE) reader.add(PlatformErrors.Items.TOO_LONG, "note")
    if ((account?.length ?: 0) > MAX_ACCOUNT) reader.add(PlatformErrors.Items.TOO_LONG, "accountNumber")
}

private fun readWidgetId(reader: Reader): UUID? {
    val text = reader.text(WIDGET_ID) ?: return null
    val id = runCatching { UUID.fromString(text) }.getOrNull()
    if (id == null) reader.add(PlatformErrors.Items.INVALID, WIDGET_ID)
    return id
}

private fun id(raw: String): UUID = runCatching { UUID.fromString(raw) }.getOrNull() ?: throw NotFoundException()

private fun view(line: SalesLineRow) = SalesLineView(line.id, line.description, line.code, line.quantity, line.unitPrice, line.amount)

private fun item(record: SalesRecord): SalesItem {
    val values = record.values
    val order = record as? OrderRow
    return SalesItem(
        record.id,
        values.title,
        values.note,
        values.accountNumber,
        values.widgetId,
        values.total,
        order?.number,
        (record as? VisitRow)?.ownerUserId,
        values.etag,
        values.createdAt,
        values.updatedAt,
        order?.deletion?.deletedAt,
        order?.deletion?.deletedBy,
    )
}

private fun view(
    record: SalesRecord,
    lines: List<SalesLineRow>,
): SalesRecordView =
    with(item(record)) {
        SalesRecordView(
            id,
            title,
            note,
            accountNumber,
            widgetId,
            total,
            number,
            ownerUserId,
            version,
            createdAt,
            updatedAt,
            deletedAt,
            deletedBy,
            lines.sortedBy { it.position }.map(::view),
        )
    }

// The values of a record and of a line as the audit log records them: the line without its place and its record.
private fun shown(record: SalesRecord): ObjectNode =
    JsonNodeFactory.instance
        .objectNode()
        .put("title", record.values.title)
        .put("note", record.values.note)
        .put("accountNumber", record.values.accountNumber)
        .put("widgetId", record.values.widgetId?.toString())
        .put("total", record.values.total)
        .apply { (record as? VisitRow)?.let { put("ownerUserId", it.ownerUserId?.toString()) } }

private fun shown(lines: List<SalesLineRow>): Map<UUID, ObjectNode> =
    lines.associate {
        it.id to
            JsonNodeFactory.instance
                .objectNode()
                .put("description", it.description)
                .put("code", it.code)
                .put("quantity", it.quantity)
                .put("unitPrice", it.unitPrice)
                .put("amount", it.amount)
    }

/** The operations of the three kinds of record. */
@org.springframework.stereotype.Component
@Suppress("LongParameterList", "TooManyFunctions")
class SalesRecords(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val sequences: SequenceAdmin,
    private val limit: LineLimit,
    private val retention: org.springframework.beans.factory.ObjectProvider<SoftDeleteRetention>,
) {
    fun <R : SalesRecord, L : SalesLineRow> create(
        kind: SalesKind<R, L>,
        body: Map<String, Any?>,
        response: HttpServletResponse,
    ): SalesRecordView {
        val errors = mutableListOf<ValidationItem>()
        val input = readRecord(body, null, errors)
        unitOfWork.run { requireWidget(input.widgetId, errors) }
        val sent = readLines(body, limit, nullIsNone = true, errors).orEmpty()
        val set = check<L>(emptyList(), sent, errors)
        val saved =
            unitOfWork.run { outbox ->
                if (kind.record == OrderRow::class.java) sequences.ensure(ORDER_SERIES, 1)
                val now = now()
                val values = SalesValues(input.title!!, input.note, BigDecimal.ZERO, UUID.randomUUID().toString(), now, now)
                values.accountNumber = input.accountNumber
                values.widgetId = input.widgetId
                val record = kind.newRecord(ids.next(), values)
                em.persist(record)
                val lines = apply(kind, record, set)
                audit.recordChange(
                    outbox,
                    MODULE,
                    kind.entity,
                    AuditKind.CREATE,
                    record.id.toString(),
                    AuditChanges.between(null, shown(record), SENSITIVE),
                )
                record(outbox, kind, record.id, emptyMap(), shown(lines))
                record to lines
            }
        // After the commit: the order has its number by then.
        val view = view(saved.first, saved.second)
        response.status = CREATED
        response.setHeader("Location", "${kind.path}/${view.id}")
        Versions.setETag(response, view.version)
        return view
    }

    fun <R : SalesRecord, L : SalesLineRow> get(
        kind: SalesKind<R, L>,
        recordId: String,
        response: HttpServletResponse,
    ): SalesRecordView {
        val view =
            unitOfWork.run {
                val record = find(kind, recordId)
                view(record, lines(kind, record.id))
            }
        Versions.setETag(response, view.version)
        return view
    }

    fun <R : SalesRecord, L : SalesLineRow> update(
        kind: SalesKind<R, L>,
        recordId: String,
        patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SalesRecordView {
        val saved =
            unitOfWork.run { outbox ->
                val record = find(kind, recordId)
                Versions.requireIfMatch(request, record.values.etag)
                val errors = mutableListOf<ValidationItem>()
                val input = readRecord(patch, record.values, errors)
                if (input.widgetId != record.values.widgetId) requireWidget(input.widgetId, errors)
                val sent = readLines(patch, limit, nullIsNone = false, errors)
                val existing = lines(kind, record.id)
                val set = check(if (sent == null) emptyList() else existing, sent.orEmpty(), errors)
                val before = shown(record)
                val linesBefore = shown(existing)
                record.values.title = input.title!!
                record.values.note = input.note
                record.values.accountNumber = input.accountNumber
                record.values.widgetId = input.widgetId
                record.values.etag = UUID.randomUUID().toString()
                record.values.updatedAt = now()
                val lines = if (sent == null) existing else apply(kind, record, set)
                audit.recordChange(
                    outbox,
                    MODULE,
                    kind.entity,
                    AuditKind.UPDATE,
                    record.id.toString(),
                    AuditChanges.between(before, shown(record), SENSITIVE),
                )
                record(outbox, kind, record.id, linesBefore, shown(lines))
                record to lines
            }
        val view = view(saved.first, saved.second)
        Versions.setETag(response, view.version)
        return view
    }

    fun <R : SalesRecord, L : SalesLineRow> delete(
        kind: SalesKind<R, L>,
        recordId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        unitOfWork.run { outbox ->
            val record = find(kind, recordId)
            Versions.requireIfMatch(request, record.values.etag)
            audit.recordChange(outbox, MODULE, kind.entity, AuditKind.DELETE, record.id.toString())
            // A record that goes for good has an entry for each of its lines; a soft delete leaves them and has none.
            if (record !is SoftDeletable || retention.getIfAvailable { SoftDeleteRetention.DEFAULT }.days() == 0L) {
                record(outbox, kind, record.id, shown(lines(kind, record.id)), emptyMap())
            }
            // An order is flagged and keeps its lines; a quote and a visit go, and the data layer removes their lines.
            em.remove(record)
        }
        response.status = NO_CONTENT
    }

    // A widget of the current tenant, or none.
    private fun requireWidget(
        id: UUID?,
        errors: MutableList<ValidationItem>,
    ) {
        if (id != null && em.find(WidgetRow::class.java, id) == null) {
            errors += ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/$WIDGET_ID"))
        }
    }

    /** What a history of [kind] shows beside the entries: the names of the linked widgets and of a visit's owner. */
    fun history(kind: SalesKind<*, *>): RecordHistory =
        RecordHistory(
            MODULE,
            kind.entity,
            references = listOf(HistoryReference(WIDGET_ID, "Widgets.Widgets.Read", { ids, _ -> widgetNames(ids) })),
            people = if (kind.record == VisitRow::class.java) listOf("ownerUserId") else emptyList(),
        )

    /** The id of a record the caller can read, else `404`: what a history is asked of. */
    fun <R : SalesRecord> idOf(
        kind: SalesKind<R, *>,
        recordId: String,
    ): UUID = unitOfWork.run { find(kind, recordId).id }

    private fun widgetNames(ids: Set<UUID>): Map<UUID, String> =
        unitOfWork.run {
            em
                .createQuery("select w from WidgetRow w where w.id in :ids", WidgetRow::class.java)
                .setParameter("ids", ids)
                .resultList
                .associate { it.id to it.name }
        }

    /** The amounts a save would store: the record that is named is looked up, and nothing is written. */
    fun <R : SalesRecord> preview(
        kind: SalesKind<R, *>,
        body: Map<String, Any?>,
    ): SalesPreview {
        val errors = mutableListOf<ValidationItem>()
        val reader = Reader(body, "", errors)
        reader.text("title")
        reader.text("note")
        val sent = readLines(body, limit, nullIsNone = true, errors).orEmpty()
        if (errors.isNotEmpty()) throw ValidationException(errors)
        body["id"]?.let { named -> unitOfWork.run { find(kind, named.toString()) } }
        val amounts = sent.map { Amounts.of(it?.quantity, it?.unitPrice) }
        return SalesPreview(Amounts.total(amounts), amounts.map(::SalesPreviewLine))
    }

    fun <R : SalesRecord> list(
        kind: SalesKind<R, *>,
        request: ListRequest,
        deleted: Boolean = false,
    ): ListPage<SalesItem> {
        // A sample: the tenant's records are few, so they are read whole and ordered here.
        val all =
            unitOfWork.run {
                val type = em.metamodel.entity(kind.record).name
                val read = { where: String -> em.createQuery("select r from $type r$where", kind.record).resultList.map(::item) }
                if (deleted) {
                    SoftDeleteViews.including(em) { read(" where r.deletion.isDeleted = true") }
                } else {
                    read("")
                }
            }
        val ascending = compareBy<SalesItem>({ it.createdAt }, { it.id })
        val order = if (request.sort.first().descending) ascending.reversed() else ascending
        val after =
            request.after.takeIf { it.size == 2 }?.let { (at, last) -> Instant.parse(at) to UUID.fromString(last) }
        return page(request, all, order, { listOf(it.createdAt.toString(), it.id.toString()) }) {
            after == null || order.compare(it, it.copy(createdAt = after.first, id = after.second)) > 0
        }
    }

    fun <L : SalesLineRow> listLines(
        kind: SalesKind<*, L>,
        parent: String,
        request: ListRequest,
    ): ListPage<SalesLineItem> {
        // Only the lines of records the caller may read.
        val records = request.equal[parent].orEmpty()
        val all =
            unitOfWork.run {
                RecordLineQueries
                    .visible(em, kind.line)
                    .filter { records.isEmpty() || it.recordId in records }
            }
        // The lines of one record stay in their order, whichever way the records are ordered.
        val byRecord = compareBy<SalesLineRow> { it.recordId }
        val order =
            (if (request.sort.first().descending) byRecord.reversed() else byRecord)
                .thenBy { it.position }
                .thenBy { it.id }
        val after =
            request.after.takeIf { it.size == 3 }?.let { (record, position, id) ->
                kind.newLine().also {
                    it.recordId = UUID.fromString(record)
                    it.position = position.toInt()
                    it.id = UUID.fromString(id)
                }
            }
        val page =
            page<SalesLineRow>(request, all, order, { listOf(it.recordId.toString(), it.position.toString(), it.id.toString()) }) {
                after == null || order.compare(it, after) > 0
            }
        @Suppress("UNCHECKED_CAST")
        return ListPage(page.items.map { kind.item(it as L) }, page.nextCursor, page.totalCount)
    }

    fun <R : SalesRecord> find(
        kind: SalesKind<R, *>,
        recordId: String,
    ): R = em.find(kind.record, id(recordId)) ?: throw NotFoundException()

    fun <L : SalesLineRow> lines(
        kind: SalesKind<*, L>,
        recordId: UUID,
    ): List<L> = RecordLineQueries.of(em, kind.line, recordId)

    private fun <T> page(
        request: ListRequest,
        rows: List<T>,
        order: Comparator<T>,
        position: (T) -> List<String>,
        /** True for a row after the cursor of the request, and for every row without one. */
        afterCursor: (T) -> Boolean,
    ): ListPage<T> {
        val rest = rows.sortedWith(order).filter(afterCursor)
        val total = if (request.includeTotal) rows.size.toLong() else null
        return cursors.page(rest.take(request.limit), request, rest.size > request.limit, position, total)
    }

    // Everything that is wrong with the record and its lines, in one answer. The rules between the lines are judged on
    // the set that the save would leave, which is the set sent.
    private fun <L : SalesLineRow> check(
        existing: List<L>,
        sent: List<LineInput?>,
        errors: MutableList<ValidationItem>,
    ): LineSet<L, LineInput> {
        val set = RecordLines.match(existing, sent, { it.id }, errors)
        sent.forEachIndexed { index, line -> line?.let { validate(it, index, errors) } }
        RecordLines.unique(sent, { it.code }, "code", errors)
        if (errors.isNotEmpty()) throw ValidationException(errors)
        return set
    }

    // The lines sent become the lines of the record: each one whole, in the order sent; one not sent is removed.
    private fun <L : SalesLineRow> apply(
        kind: SalesKind<*, L>,
        record: SalesRecord,
        set: LineSet<L, LineInput>,
    ): List<L> {
        val lines =
            set.sent.map { (index, input, existing) ->
                val line =
                    existing ?: kind.newLine().also {
                        it.id = ids.next()
                        it.recordId = record.id
                    }
                line.position = index
                line.description = input.description!!
                line.code = input.code
                line.quantity = input.quantity!!
                line.unitPrice = input.unitPrice!!
                line.amount = Amounts.of(input.quantity, input.unitPrice)!!
                if (existing == null) em.persist(line)
                line
            }
        set.removed.forEach(em::remove)
        record.values.total = Amounts.total(lines.map { it.amount })
        return lines
    }

    private fun record(
        outbox: Outbox,
        kind: SalesKind<*, *>,
        recordId: UUID,
        before: Map<UUID, ObjectNode>,
        after: Map<UUID, ObjectNode>,
    ) = audit.recordLines(outbox, MODULE, kind.lineEntity, recordId.toString(), before, after)

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}

/** The orders of the current tenant: a deleted one keeps its lines, hidden with it, and can be restored or purged. */
@RestController
@Suppress("LongParameterList", "TooManyFunctions")
class OrdersController(
    private val records: SalesRecords,
    private val histories: RecordHistoryEndpoints,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock,
    private val deletedList: SoftDeleteEndpoints,
    private val softDelete: SoftDeleteOperations,
    private val target: SoftDeleteTarget<OrderRow>,
) {
    @GetMapping("/api/v1/orders")
    @EolentOperation("salesOrdersList")
    @EolentList(
        sortable = ["createdAt"],
        defaultSort = "createdAt",
        filters = [ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)],
    )
    fun list(request: ListRequest): ListPage<SalesItem> =
        records.list(ORDERS, request, deletedList.requestsDeleted(request, RESTORE, PURGE))

    @GetMapping("/api/v1/orders/{orderId}/history")
    @EolentOperation("salesOrdersHistory", alsoRequires = ["Sales.Orders.Read"])
    fun history(
        @PathVariable orderId: String,
        query: HistoryQuery,
        response: HttpServletResponse,
    ): RecordHistoryPage = histories.page(records.history(ORDERS), query, response) { records.idOf(ORDERS, orderId) }

    @PostMapping("/api/v1/orders")
    @EolentOperation("salesOrdersCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): SalesRecordView = records.create(ORDERS, body, response)

    @PostMapping("/api/v1/orders/actions/preview")
    @EolentOperation("salesOrdersPreview")
    fun preview(
        @RequestBody body: Map<String, Any?>,
    ): SalesPreview = records.preview(ORDERS, body)

    @GetMapping("/api/v1/orders/{orderId}")
    @EolentOperation("salesOrdersGet")
    fun get(
        @PathVariable orderId: String,
        response: HttpServletResponse,
    ): SalesRecordView = records.get(ORDERS, orderId, response)

    @PatchMapping("/api/v1/orders/{orderId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("salesOrdersUpdate", ifMatch = true)
    fun update(
        @PathVariable orderId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SalesRecordView = records.update(ORDERS, orderId, patch, request, response)

    @DeleteMapping("/api/v1/orders/{orderId}")
    @EolentOperation("salesOrdersDelete", ifMatch = true)
    fun delete(
        @PathVariable orderId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = records.delete(ORDERS, orderId, request, response)

    @PostMapping("/api/v1/orders/{orderId}/actions/restore")
    @EolentOperation("salesOrdersRestore")
    fun restore(
        @PathVariable orderId: String,
        response: HttpServletResponse,
    ): SalesRecordView {
        val restored =
            unitOfWork.run { outbox ->
                val row = softDelete.restore(target, id(orderId), outbox)
                row.values.etag = UUID.randomUUID().toString()
                row.values.updatedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
                view(row, records.lines(ORDERS, row.id))
            }
        Versions.setETag(response, restored.version)
        return restored
    }

    @PostMapping("/api/v1/orders/{orderId}/actions/purge")
    @EolentOperation("salesOrdersPurge")
    fun purge(
        @PathVariable orderId: String,
        response: HttpServletResponse,
    ) {
        unitOfWork.run { outbox -> softDelete.purge(target, id(orderId), outbox) }
        response.status = NO_CONTENT
    }

    @GetMapping("/api/v1/order-lines")
    @EolentOperation("salesOrderLinesList")
    @EolentList(sortable = [ORDER_ID], defaultSort = ORDER_ID, filters = [ListFilter(ORDER_ID, ListFilterType.UUID)])
    fun listLines(request: ListRequest): ListPage<SalesLineItem> = records.listLines(ORDERS, ORDER_ID, request)
}

/** The quotes of the current tenant: deleted for good, with their lines. */
@RestController
class QuotesController(
    private val records: SalesRecords,
    private val histories: RecordHistoryEndpoints,
) {
    @GetMapping("/api/v1/quotes")
    @EolentOperation("salesQuotesList")
    @EolentList(sortable = ["createdAt"], defaultSort = "createdAt")
    fun list(request: ListRequest): ListPage<SalesItem> = records.list(QUOTES, request)

    @GetMapping("/api/v1/quotes/{quoteId}/history")
    @EolentOperation("salesQuotesHistory", alsoRequires = ["Sales.Quotes.Read"])
    fun history(
        @PathVariable quoteId: String,
        query: HistoryQuery,
        response: HttpServletResponse,
    ): RecordHistoryPage = histories.page(records.history(QUOTES), query, response) { records.idOf(QUOTES, quoteId) }

    @PostMapping("/api/v1/quotes")
    @EolentOperation("salesQuotesCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): SalesRecordView = records.create(QUOTES, body, response)

    @PostMapping("/api/v1/quotes/actions/preview")
    @EolentOperation("salesQuotesPreview")
    fun preview(
        @RequestBody body: Map<String, Any?>,
    ): SalesPreview = records.preview(QUOTES, body)

    @GetMapping("/api/v1/quotes/{quoteId}")
    @EolentOperation("salesQuotesGet")
    fun get(
        @PathVariable quoteId: String,
        response: HttpServletResponse,
    ): SalesRecordView = records.get(QUOTES, quoteId, response)

    @PatchMapping("/api/v1/quotes/{quoteId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("salesQuotesUpdate", ifMatch = true)
    fun update(
        @PathVariable quoteId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SalesRecordView = records.update(QUOTES, quoteId, patch, request, response)

    @DeleteMapping("/api/v1/quotes/{quoteId}")
    @EolentOperation("salesQuotesDelete", ifMatch = true)
    fun delete(
        @PathVariable quoteId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = records.delete(QUOTES, quoteId, request, response)

    @GetMapping("/api/v1/quote-lines")
    @EolentOperation("salesQuoteLinesList")
    @EolentList(sortable = [QUOTE_ID], defaultSort = QUOTE_ID, filters = [ListFilter(QUOTE_ID, ListFilterType.UUID)])
    fun listLines(request: ListRequest): ListPage<SalesLineItem> = records.listLines(QUOTES, QUOTE_ID, request)
}

/** The visits: of the person who made them, unless the caller holds `ReadAll` or `WriteAll`. */
@RestController
class VisitsController(
    private val records: SalesRecords,
    private val histories: RecordHistoryEndpoints,
) {
    @GetMapping("/api/v1/visits")
    @EolentOperation("salesVisitsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "createdAt")
    fun list(request: ListRequest): ListPage<SalesItem> = records.list(VISITS, request)

    @GetMapping("/api/v1/visits/{visitId}/history")
    @EolentOperation("salesVisitsHistory", alsoRequires = ["Sales.Visits.Read"])
    fun history(
        @PathVariable visitId: String,
        query: HistoryQuery,
        response: HttpServletResponse,
    ): RecordHistoryPage = histories.page(records.history(VISITS), query, response) { records.idOf(VISITS, visitId) }

    @PostMapping("/api/v1/visits")
    @EolentOperation("salesVisitsCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): SalesRecordView = records.create(VISITS, body, response)

    @PostMapping("/api/v1/visits/actions/preview")
    @EolentOperation("salesVisitsPreview")
    fun preview(
        @RequestBody body: Map<String, Any?>,
    ): SalesPreview = records.preview(VISITS, body)

    @GetMapping("/api/v1/visits/{visitId}")
    @EolentOperation("salesVisitsGet")
    fun get(
        @PathVariable visitId: String,
        response: HttpServletResponse,
    ): SalesRecordView = records.get(VISITS, visitId, response)

    @PatchMapping("/api/v1/visits/{visitId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("salesVisitsUpdate", ifMatch = true)
    fun update(
        @PathVariable visitId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SalesRecordView = records.update(VISITS, visitId, patch, request, response)

    @DeleteMapping("/api/v1/visits/{visitId}")
    @EolentOperation("salesVisitsDelete", ifMatch = true)
    fun delete(
        @PathVariable visitId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = records.delete(VISITS, visitId, request, response)

    @GetMapping("/api/v1/visit-lines")
    @EolentOperation("salesVisitLinesList")
    @EolentList(sortable = [VISIT_ID], defaultSort = VISIT_ID, filters = [ListFilter(VISIT_ID, ListFilterType.UUID)])
    fun listLines(request: ListRequest): ListPage<SalesLineItem> = records.listLines(VISITS, VISIT_ID, request)
}

@Configuration(proxyBeanMethods = false)
open class SalesSoftDelete {
    @Bean
    open fun orderTarget(): SoftDeleteTarget<OrderRow> = SoftDeleteTarget(OrderRow::class.java, MODULE, "Order")
}
