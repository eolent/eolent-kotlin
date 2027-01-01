package com.eolentislabs.eolent.samples.conformance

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
import com.eolentislabs.eolent.kernel.errors.WarningRecord
import com.eolentislabs.eolent.kernel.errors.Warnings
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.web.api.EolentWarns
import com.eolentislabs.eolent.web.api.ImportAction
import com.eolentislabs.eolent.web.api.ImportEndpoints
import com.eolentislabs.eolent.web.api.ImportResponse
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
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
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

// The entity of the conformance category "warnings" (hub spec/warnings.md). A deal warns of a name that another deal has
// (which needs a permission), of a large amount and of the delete of a won deal, and refuses a discount above 50. Every
// change runs in a serializable transaction, so that the rules are judged again on what is there when it is saved.

private const val MODULE = "deals"
private const val ENTITY = "Deal"
private const val CREATED = 201
private const val NO_CONTENT = 204
private const val MAX_NAME = 200
private const val OPEN = "open"
private const val WON = "won"

private val LARGE = BigDecimal(1000)
private val MAX_AMOUNT = BigDecimal(1_000_000_000)
private val MAX_DISCOUNT = BigDecimal(100)
private val TOO_HIGH = BigDecimal(50)

/** The create request of a deal. */
data class DealBody(
    val name: String?,
    val amount: BigDecimal?,
    val discount: BigDecimal?,
    val state: String?,
)

/** A deal, as the API represents it. */
data class Deal(
    val id: UUID,
    val name: String,
    val amount: BigDecimal,
    val discount: BigDecimal,
    val state: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A deal as it is stored. */
@Entity
@Table(name = "deal")
open class DealRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = MAX_NAME) open var name: String = "",
    @field:Column(nullable = false, precision = 18, scale = 2) open var amount: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false, precision = 5, scale = 2) open var discount: BigDecimal = BigDecimal.ZERO,
    @field:Column(nullable = false, length = 10) open var state: String = OPEN,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    open fun toDeal(): Deal = Deal(id, name, amount, discount, state, etag, createdAt, updatedAt)
}

private fun invalid(name: String) = ValidationException(listOf(dealItem(PlatformErrors.Items.INVALID, name)))

private fun dealItem(
    code: ErrorCode,
    name: String,
) = ValidationItem(code, ProblemLocation.Pointer("/$name"))

private fun rule(name: String) = ErrorCode("Deals.Deal.$name")

/** The create request and the merge patch of a deal: reading a body and checking the form of its values. */
object DealInput {
    fun read(body: Map<String, Any?>): DealBody =
        DealBody(text(body, "name"), number(body, "amount"), number(body, "discount"), text(body, "state"))

    private fun text(
        body: Map<String, Any?>,
        name: String,
    ): String? = body[name]?.let { it as? String ?: throw invalid(name) }

    private fun number(
        body: Map<String, Any?>,
        name: String,
    ): BigDecimal? = body[name]?.let { BigDecimal((it as? Number ?: throw invalid(name)).toString()) }

    /** What is wrong here stops the request before the rules run. */
    fun validate(body: DealBody) {
        val name = body.name.orEmpty()
        val problems =
            listOfNotNull(
                dealItem(PlatformErrors.Items.REQUIRED, "name").takeIf { name.isBlank() },
                dealItem(PlatformErrors.Items.TOO_LONG, "name").takeIf { name.length > MAX_NAME },
                dealItem(PlatformErrors.Items.INVALID, "amount").takeIf { !within(body.amount, MAX_AMOUNT) },
                dealItem(PlatformErrors.Items.INVALID, "discount").takeIf { !within(body.discount, MAX_DISCOUNT) },
                dealItem(PlatformErrors.Items.INVALID, "state").takeIf { (body.state ?: OPEN) !in setOf(OPEN, WON) },
            )
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    private fun within(
        value: BigDecimal?,
        max: BigDecimal,
    ): Boolean = value == null || (value.signum() >= 0 && value <= max)
}

/** The rules of a deal that a person may confirm, and the one that nobody may. */
@org.springframework.stereotype.Component
class DealRules(
    private val em: EntityManager,
    private val warnings: Warnings,
) {
    /** The rules of a create and of a change. A rule that looks at one value is asked when that value is being saved. */
    fun saved(
        row: DealRow,
        record: WarningRecord,
        nameChanged: Boolean,
        amountChanged: Boolean,
    ) {
        val problems = mutableListOf<ValidationItem>()
        if (row.discount > TOO_HIGH) problems += dealItem(rule("DiscountTooHigh"), "discount")
        if (nameChanged) namesake(row, record, problems)
        if (amountChanged && row.amount > LARGE) {
            warnings.add(problems, record, rule("LargeAmount"), listOf(row.amount), ProblemLocation.Pointer("/amount"))
        }
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    fun deleted(row: DealRow) {
        val problems = mutableListOf<ValidationItem>()
        if (row.state == WON) warnings.add(problems, WarningRecord.existing(row.id), rule("AlreadyWon"), listOf(row.state))
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    private fun namesake(
        row: DealRow,
        record: WarningRecord,
        problems: MutableList<ValidationItem>,
    ) {
        val others =
            em
                .createQuery("select d.id from DealRow d where d.name = :name and d.id <> :id", UUID::class.java)
                .setParameter("name", row.name)
                .setParameter("id", row.id)
                .resultList
        if (others.isEmpty()) return
        val facts = listOf(row.name, others.sorted())
        warnings.add(problems, record, rule("NameExists"), facts, ProblemLocation.Pointer("/name"))
    }
}

/** The use cases of deals. */
@org.springframework.stereotype.Component
@Suppress("LongParameterList")
class Deals(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val rules: DealRules,
) {
    /** The one create, of a request and of a row of an import. */
    fun create(body: DealBody): Deal {
        DealInput.validate(body)
        return unitOfWork.runSerializable { outbox ->
            val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
            val row =
                DealRow(
                    ids.next(),
                    body.name!!,
                    body.amount ?: BigDecimal.ZERO,
                    body.discount ?: BigDecimal.ZERO,
                    body.state ?: OPEN,
                    UUID.randomUUID().toString(),
                    now,
                    now,
                )
            rules.saved(row, WarningRecord.creating(row.id), nameChanged = true, amountChanged = true)
            em.persist(row)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
            row.toDeal()
        }
    }

    fun get(dealId: String): Deal = unitOfWork.run { find(dealId).toDeal() }

    /** Changes a deal; [check] sees the version it has before anything else is looked at. */
    fun change(
        dealId: String,
        patch: Map<String, Any?>,
        check: (String) -> Unit,
    ): Deal =
        unitOfWork.runSerializable { outbox ->
            val row = find(dealId)
            check(row.etag)
            val before = shown(row)
            val (name, amount) = row.name to row.amount
            apply(row, patch)
            val amountChanged = row.amount.compareTo(amount) != 0
            rules.saved(row, WarningRecord.existing(row.id), row.name != name, amountChanged)
            row.etag = UUID.randomUUID().toString()
            row.updatedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), AuditChanges.between(before, shown(row)))
            row.toDeal()
        }

    /** Deletes a deal; [check] as of [change]. */
    fun remove(
        dealId: String,
        check: (String) -> Unit,
    ) {
        unitOfWork.runSerializable { outbox ->
            val row = find(dealId)
            check(row.etag)
            rules.deleted(row)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            em.remove(row)
        }
    }

    // A null cannot clear a value: each is required.
    private fun apply(
        row: DealRow,
        patch: Map<String, Any?>,
    ) {
        val sent = DealInput.read(patch)
        val body =
            DealBody(
                if ("name" in patch) sent.name.orEmpty() else row.name,
                if ("amount" in patch) sent.amount ?: throw invalid("amount") else row.amount,
                if ("discount" in patch) sent.discount ?: throw invalid("discount") else row.discount,
                if ("state" in patch) sent.state.orEmpty() else row.state,
            )
        DealInput.validate(body)
        row.name = body.name!!
        row.amount = body.amount!!
        row.discount = body.discount!!
        row.state = body.state!!
    }

    private fun find(dealId: String): DealRow {
        val id = runCatching { UUID.fromString(dealId) }.getOrNull() ?: throw NotFoundException()
        return em.find(DealRow::class.java, id) ?: throw NotFoundException()
    }

    private fun shown(row: DealRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("name", row.name)
            .put("amount", row.amount)
            .put("discount", row.discount)
            .put("state", row.state)
            .put("createdAt", row.createdAt.toString())
}

@RestController
class DealsController(
    private val deals: Deals,
    private val imports: ImportEndpoints,
    private val dealImport: ImportAction<DealBody>,
) {
    @PostMapping("/api/v1/deals")
    @EolentOperation("dealsDealsCreate", idempotent = true)
    @EolentWarns
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Deal {
        val created = deals.create(DealInput.read(body))
        response.status = CREATED
        response.setHeader("Location", "/api/v1/deals/${created.id}")
        Versions.setETag(response, created.version)
        return created
    }

    @PostMapping("/api/v1/deals/actions/import")
    @EolentOperation("dealsDealsImport", idempotent = true, alsoRequires = ["Deals.Deals.Create"], dryRunUnkeyed = true)
    fun importDeals(request: HttpServletRequest): ImportResponse = imports.run(dealImport, request)

    @GetMapping("/api/v1/deals/{dealId}")
    @EolentOperation("dealsDealsGet")
    fun get(
        @PathVariable dealId: String,
        response: HttpServletResponse,
    ): Deal = deals.get(dealId).also { Versions.setETag(response, it.version) }

    @PatchMapping("/api/v1/deals/{dealId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("dealsDealsUpdate", ifMatch = true)
    @EolentWarns
    fun update(
        @PathVariable dealId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Deal {
        val changed = deals.change(dealId, patch) { Versions.requireIfMatch(request, it) }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/deals/{dealId}")
    @EolentOperation("dealsDealsDelete", ifMatch = true)
    @EolentWarns
    fun delete(
        @PathVariable dealId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        deals.remove(dealId) { Versions.requireIfMatch(request, it) }
        response.status = NO_CONTENT
    }
}

/** What the kernel needs to import deals. */
@Configuration(proxyBeanMethods = false)
class DealImportConfiguration {
    @Bean
    fun dealImport(deals: Deals): ImportAction<DealBody> =
        ImportAction(
            module = MODULE,
            entity = ENTITY,
            collectionPath = "/api/v1/deals",
            operationPrefix = "dealsDeals",
            importPermission = "Deals.Deals.Import",
            createPermission = "Deals.Deals.Create",
            properties = setOf("name", "amount", "discount", "state"),
            read = DealInput::read,
            validate = DealInput::validate,
            create = { deals.create(it).id },
        )
}
