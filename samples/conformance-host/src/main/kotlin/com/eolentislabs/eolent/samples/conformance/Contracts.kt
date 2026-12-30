package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.numbering.RequiresNumber
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ImportAction
import com.eolentislabs.eolent.web.api.ImportEndpoints
import com.eolentislabs.eolent.web.api.ImportKey
import com.eolentislabs.eolent.web.api.ImportMatch
import com.eolentislabs.eolent.web.api.ImportReference
import com.eolentislabs.eolent.web.api.ImportResponse
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

// The two entities of the conformance category "import" (hub spec/import.md). A contract has a key (its number), a second
// unique property that only the database enforces (its code), a number without gaps that the server gives (its serial)
// and a link to a partner, which has no key. The import is the ordinary create, which the kernel runs for many rows.

private const val SERIES = "contracts.serial"
private const val CREATED = 201
private const val MAX_TEXT = 200
private const val MAX_CODE = 60
private const val MODULE = "contracts"

/** The create request of a contract. */
data class ContractBody(
    val number: String?,
    val title: String?,
    val code: String?,
    val partnerId: UUID?,
)

/** A contract, as the API represents it. */
data class Contract(
    val id: UUID,
    val number: String,
    val title: String,
    val code: String?,
    val partnerId: UUID?,
    val serial: Long,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A partner, as the API represents it. */
data class Partner(
    val id: UUID,
    val name: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A contract as it is stored: the unit of work numbers it when it is saved. */
@Entity
@Table(name = "contract")
open class ContractRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = MAX_CODE) open var number: String = "",
    @field:Column(nullable = false, length = MAX_TEXT) open var title: String = "",
    @field:Column(length = MAX_CODE) open var code: String? = null,
    @field:Column(name = "partner_id") open var partnerId: UUID? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity(),
    RequiresNumber {
    // Nullable: the row is inserted before the unit of work gives it its number, in the same transaction.
    @field:Column(name = "serial_no")
    open var serial: Long? = null

    @get:Transient
    override val numberSequenceKey: String? get() = if (serial == null) SERIES else null

    override fun assignNumber(counter: Long) {
        serial = counter
    }

    open fun toContract(): Contract = Contract(id, number, title, code, partnerId, checkNotNull(serial), etag, createdAt, updatedAt)
}

/** A partner as it is stored: named, with no key. */
@Entity
@Table(name = "partner")
open class PartnerRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = MAX_TEXT) open var name: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity()

private fun item(
    code: ErrorCode,
    name: String,
) = ValidationItem(code, ProblemLocation.Pointer("/$name"))

private fun invalid(name: String) = ValidationException(listOf(item(PlatformErrors.Items.INVALID, name)))

private fun now(clock: Clock): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

/** The create request of a contract: reading its body and its validation. */
object ContractInput {
    /** The body as the create request: a value of the wrong type is refused at its property. */
    fun read(body: Map<String, Any?>): ContractBody {
        fun text(name: String): String? = body[name]?.let { it as? String ?: throw invalid(name) }
        val partner = text("partnerId")?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw invalid("partnerId") }
        return ContractBody(text("number"), text("title"), text("code"), partner)
    }

    fun validate(body: ContractBody) {
        val problems =
            listOfNotNull(
                problem("number", body.number, required = true, max = MAX_CODE),
                problem("title", body.title, required = true, max = MAX_TEXT),
                problem("code", body.code, required = false, max = MAX_CODE),
            )
        if (problems.isNotEmpty()) throw ValidationException(problems)
    }

    private fun problem(
        name: String,
        value: String?,
        required: Boolean,
        max: Int,
    ): ValidationItem? =
        when {
            value.isNullOrBlank() -> item(PlatformErrors.Items.REQUIRED, name).takeIf { required }
            value.length > max -> item(PlatformErrors.Items.TOO_LONG, name)
            else -> null
        }
}

/** The use cases of partners. */
@org.springframework.stereotype.Component
class Partners(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
) {
    fun named(names: List<String>): List<ImportMatch> =
        unitOfWork.run {
            em
                .createQuery("select p from PartnerRow p where lower(trim(p.name)) in :names", PartnerRow::class.java)
                .setParameter("names", names)
                .resultList
                .map { ImportMatch(it.name, it.id) }
        }

    fun create(name: Any?): Partner {
        if (name !is String || name.isBlank() || name.length > MAX_TEXT) throw invalid("name")
        return unitOfWork.run { outbox ->
            val now = now(clock)
            val row = PartnerRow(ids.next(), name, UUID.randomUUID().toString(), now, now).also(em::persist)
            val entry =
                JsonNodeFactory.instance
                    .objectNode()
                    .put("id", row.id.toString())
                    .put("name", name)
            audit.recordChange(outbox, MODULE, "Partner", AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, entry))
            Partner(row.id, row.name, row.etag, row.createdAt, row.updatedAt)
        }
    }
}

/** The use cases of contracts. */
@org.springframework.stereotype.Component
@Suppress("LongParameterList")
class Contracts(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val sequences: SequenceAdmin,
) {
    fun create(body: ContractBody): Contract {
        ContractInput.validate(body)
        try {
            val row =
                unitOfWork.run { outbox ->
                    if (body.partnerId != null && em.find(PartnerRow::class.java, body.partnerId) == null) {
                        throw ValidationException(listOf(item(PlatformErrors.Items.UNKNOWN_VALUE, "partnerId")))
                    }
                    sequences.ensure(SERIES, 1)
                    val now = now(clock)
                    val row =
                        ContractRow(
                            ids.next(),
                            body.number!!,
                            body.title!!,
                            body.code,
                            body.partnerId,
                            UUID.randomUUID().toString(),
                            now,
                            now,
                        ).also(em::persist)
                    audit.recordChange(
                        outbox,
                        MODULE,
                        "Contract",
                        AuditKind.CREATE,
                        row.id.toString(),
                        AuditChanges.between(null, shown(row)),
                    )
                    row
                }
            return row.toContract()
        } catch (violation: UniqueViolationException) {
            throw when {
                violation.constraintName == "ux_contract_number" -> taken("NumberTaken", "number", body.number)
                violation.constraintName == "ux_contract_code" -> taken("CodeTaken", "code", body.code)
                else -> violation
            }
        }
    }

    /** The id of the contract of the current tenant with this number; it compares as the unique index does. */
    fun withNumber(number: String): UUID? =
        unitOfWork.run {
            em
                .createQuery("select c.id from ContractRow c where c.number = :number", UUID::class.java)
                .setParameter("number", number)
                .resultList
                .firstOrNull()
        }

    // The tenant's contracts, ordered by their serial; [after] is the serial of the last one of the previous page.
    fun list(
        after: Long?,
        descending: Boolean,
        limit: Int,
    ): List<Contract> =
        unitOfWork.run {
            val where = if (after == null) "" else " where c.serial ${if (descending) "<" else ">"} :after"
            val order = if (descending) "desc" else "asc"
            val query = em.createQuery("select c from ContractRow c$where order by c.serial $order", ContractRow::class.java)
            after?.let { query.setParameter("after", it) }
            query.setMaxResults(limit).resultList.map { it.toContract() }
        }

    fun count(): Long = unitOfWork.run { em.createQuery("select count(c) from ContractRow c", Long::class.javaObjectType).singleResult }

    private fun shown(row: ContractRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("number", row.number)
            .put("title", row.title)
            .put("code", row.code)
            .put("partnerId", row.partnerId?.toString())
            .put("createdAt", row.createdAt.toString())

    private fun taken(
        code: String,
        name: String,
        value: String?,
    ) = ModuleException(
        ErrorType(ErrorCode.module("Contracts", "Contracts", code), CONFLICT),
        "The contract $name is taken.",
        mapOf(name to value),
    )

    private companion object {
        const val CONFLICT = 409
    }
}

@RestController
class ContractsController(
    private val contracts: Contracts,
    private val partners: Partners,
    private val cursors: ListCursors,
    private val imports: ImportEndpoints,
    private val import: ImportAction<ContractBody>,
) {
    @GetMapping("/api/v1/contracts")
    @EolentOperation("contractsContractsList")
    @EolentList(sortable = ["serial"], defaultSort = "serial")
    fun list(request: ListRequest): ListPage<Contract> {
        val after = request.after.singleOrNull()?.toLong()
        val found = contracts.list(after, request.sort.first().descending, request.limit + 1)
        val total = if (request.includeTotal) contracts.count() else null
        return cursors.page(found.take(request.limit), request, found.size > request.limit, { listOf(it.serial.toString()) }, total)
    }

    @PostMapping("/api/v1/contracts")
    @EolentOperation("contractsContractsCreate", idempotent = true)
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Contract {
        val created = contracts.create(ContractInput.read(body))
        response.status = CREATED
        response.setHeader("Location", "/api/v1/contracts/${created.id}")
        Versions.setETag(response, created.version)
        return created
    }

    @PostMapping("/api/v1/contracts/actions/import")
    @EolentOperation(
        "contractsContractsImport",
        idempotent = true,
        alsoRequires = ["Contracts.Contracts.Create"],
        dryRunUnkeyed = true,
    )
    fun importContracts(request: HttpServletRequest): ImportResponse = imports.run(import, request)

    @PostMapping("/api/v1/partners")
    @EolentOperation("contractsPartnersCreate")
    fun createPartner(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Partner {
        val created = partners.create(body["name"])
        response.status = CREATED
        response.setHeader("Location", "/api/v1/partners/${created.id}")
        Versions.setETag(response, created.version)
        return created
    }
}

/** What the kernel needs to import contracts. */
@Configuration(proxyBeanMethods = false)
class ContractImportConfiguration {
    @Bean
    fun contractImport(
        contracts: Contracts,
        partners: Partners,
    ): ImportAction<ContractBody> =
        ImportAction(
            module = MODULE,
            entity = "Contract",
            collectionPath = "/api/v1/contracts",
            operationPrefix = "contractsContracts",
            importPermission = "Contracts.Contracts.Import",
            createPermission = "Contracts.Contracts.Create",
            properties = setOf("number", "title", "code", "partnerId"),
            read = ContractInput::read,
            validate = ContractInput::validate,
            create = { contracts.create(it).id },
            key = ImportKey("number", of = { it.number }, find = { body -> body.number?.let(contracts::withNumber) }),
            references = listOf(ImportReference("partnerId", partners::named)),
        )
}
