package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.data.OwnedFilters
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteFilters
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeletion
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.jobs.contracts.JobStarter
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.mail.MailMessage
import com.eolentislabs.eolent.kernel.mail.MailSender
import com.eolentislabs.eolent.kernel.numbering.RequiresNumber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.LoadPart
import com.eolentislabs.eolent.load.LoadRecord
import com.eolentislabs.eolent.load.LoadSeries
import com.eolentislabs.eolent.load.LoadUserDirectory
import com.eolentislabs.eolent.load.LoadWriter
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Transient
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.Version
import org.hibernate.annotations.Filter
import org.slf4j.LoggerFactory
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

// A small application of invented shops: customers and their invoices, with creates that publish, send and queue, as a
// real module does.

@Entity
@Table(name = "sales_customer", uniqueConstraints = [UniqueConstraint(columnNames = ["tenant_id", "code"])])
@Filter(name = SoftDeleteFilters.NAME)
open class Customer(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 20) open var code: String = "",
    @field:Column(nullable = false, length = 50) open var name: String = "",
    @field:Column(length = 200) open var note: String? = null,
    open var referredById: UUID? = null,
    open var sellerId: UUID? = null,
    open var profile: JsonField? = null,
) : TenantScopedEntity(),
    SoftDeletable {
    @field:Column(nullable = false, precision = 19, scale = 2)
    open var invoiceTotal: BigDecimal = BigDecimal.ZERO

    @field:Version
    open var version: Long = 0

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()
}

/** Parts of a record inside one another: a number in the inner one is checked like any other. */
@Embeddable
open class Discount(
    @field:Column(name = "discount_rate", precision = 5, scale = 2) open var rate: BigDecimal? = BigDecimal.ZERO,
)

@Embeddable
open class Terms(
    @field:Embedded open var discount: Discount = Discount(),
)

@Entity
@Table(name = "sales_invoice")
open class Invoice(
    @field:Id open var id: UUID = UUID(0, 0),
    open var customerId: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 30) open var number: String = "",
    @field:Column(nullable = false, precision = 12, scale = 2) open var total: BigDecimal = BigDecimal.ZERO,
    open var issuedOn: LocalDate = LocalDate.EPOCH,
    open var paidAt: Instant? = null,
    open var sellerId: UUID? = null,
    @field:Embedded open var terms: Terms = Terms(),
) : TenantScopedEntity()

@Entity
@Table(name = "sales_line_number")
open class LineNumber(
    @field:Id open var id: UUID = UUID(0, 0),
) : TenantScopedEntity(),
    RequiresNumber {
    open var number: String? = null

    @field:Transient
    private var waiting: String? = "sales.line"

    override val numberSequenceKey: String? get() = waiting

    override fun assignNumber(counter: Long) {
        number = counter.toString()
        waiting = null
    }
}

@Entity
@Table(name = "sales_deal")
@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Sales.Deals.ReadAll' in (:held) or owner_user_id = :userId)")
open class Deal(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : PersonOwnedEntity() {
    override val writeAllPermission: String get() = "Sales.Deals.WriteAll"
}

@Entity
@Table(name = "sales_project")
@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Sales.Projects.ReadAll' in (:held) or owner_user_id = :userId)")
open class Project(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : PersonOwnedEntity() {
    @field:Version
    open var version: Long = 0

    override val writeAllPermission: String get() = "Sales.Projects.WriteAll"
}

@Entity
@Table(name = "sales_project_note")
open class ProjectNote(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false) open var projectId: UUID = UUID(0, 0),
) : TenantScopedEntity()

class CreateProject(
    val title: String,
)

class CreateDeal(
    val title: String,
)

/** The users of the tenants, as the identity module of an application knows them. */
class Users : LoadUserDirectory {
    val all = mutableListOf<Triple<UUID, UUID, String>>()

    override fun findByEmail(email: String): List<UUID> =
        all.filter { it.first == TenantContext.requireTenantId() && it.third.equals(email, ignoreCase = true) }.map { it.second }

    override fun exists(userId: UUID): Boolean = all.any { it.first == TenantContext.requireTenantId() && it.second == userId }
}

class CreateCustomer(
    val code: String,
    val name: String,
    val note: String? = null,
    val referredById: UUID? = null,
    val sellerId: UUID? = null,
    val profile: JsonField? = null,
)

class CreateInvoice(
    val customerId: UUID,
    val number: String,
    val total: BigDecimal,
    val issuedOn: LocalDate,
    val paidAt: Instant? = null,
    val sellerId: UUID? = null,
    val discountRate: BigDecimal? = null,
)

/** What a test does to the creates of the application. */
class Switches {
    /** Called before each create with the code or number of the record. */
    var before: ((String) -> Unit)? = null
    var rebuilt = 0

    /** The code of a customer whose create makes a save that fails, and goes on. */
    var failedSaveFor: String? = null

    /** The code of a customer whose create runs a unit of work that fails for no reason of the database, and goes on. */
    var failedCheckFor: String? = null

    /** Called inside the rebuild of the customers. */
    var rebuilding: (() -> Unit)? = null
    var creates = 0
    var assignNumber = false
    var ownId = false
    var queueDirectly = true

    /** Called with the id of the record before an update and before a delete. */
    var beforeUpdate: ((UUID) -> Unit)? = null
    var beforeDelete: ((UUID) -> Unit)? = null

    /** Who the create of a project gives it to, in a second save. */
    var adoptedBy: UUID? = null

    /** The record that the update of another one changes too, or null. */
    var alsoChanges: ((UUID) -> UUID?)? = null

    /** Called inside the delete of a project, after its row is gone from the transaction. */
    var afterDelete: ((UUID) -> Unit)? = null
}

@Suppress("LongParameterList")
open class SalesUseCases(
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val ids: IdGenerator,
    private val mail: MailSender,
    private val jobs: JobStarter,
    private val writer: OutboxWriter,
    private val events: EventEnvelopeFactory,
    private val switches: Switches,
    private val audit: AuditTrail,
) {
    private val log = LoggerFactory.getLogger("Sales")

    /** What an ordinary create does: a record, an event, an e-mail, a job run, an event written on its own and a log line. */
    fun createCustomer(request: CreateCustomer): UUID {
        if (switches.failedSaveFor == request.code) {
            // A second row of the load key: the save fails, and the create goes on as if nothing had happened.
            try {
                unitOfWork.run { _ ->
                    em.createNativeQuery("insert into eolent_load_key (id, fingerprint) values (1, 'again')").executeUpdate()
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") refused: RuntimeException,
            ) {
                System.getLogger("sales").log(System.Logger.Level.DEBUG, "The second key is refused", refused)
            }
        }
        if (switches.failedCheckFor == request.code) {
            try {
                unitOfWork.run { _ -> error("Not allowed here") }
            } catch (
                @Suppress("TooGenericExceptionCaught") refused: RuntimeException,
            ) {
                System.getLogger("sales").log(System.Logger.Level.DEBUG, "The check is refused", refused)
            }
        }
        val id =
            unitOfWork.run { outbox ->
                switches.before?.invoke(request.code)
                switches.creates++
                val id = if (switches.ownId) UUID.randomUUID() else ids.next()
                em.persist(Customer(id, request.code, request.name, request.note, request.referredById, request.sellerId, request.profile))
                if (switches.assignNumber) em.persist(LineNumber(ids.next()))
                outbox.publish("sales.customer.created", mapOf("code" to request.code))
                mail.queue(MailMessage("welcome-${request.code}", listOf("jana@example.com"), "s", "t"))
                id
            }
        jobs.start("Sales.Customers.Sync")
        if (switches.queueDirectly) {
            writer.write(listOf(events.create("sales.customer.created", mapOf("code" to request.code))))
        }
        log.error("created {}", request.name)
        return id
    }

    fun createDeal(request: CreateDeal): UUID =
        unitOfWork.run { _ ->
            val id = ids.next()
            em.persist(Deal(id, request.title))
            id
        }

    fun updateCustomer(
        id: UUID,
        request: CreateCustomer,
    ) {
        switches.beforeUpdate?.invoke(id)
        unitOfWork.run { outbox ->
            val customer = checkNotNull(em.find(Customer::class.java, id))
            customer.code = request.code
            customer.name = request.name
            customer.note = request.note
            customer.referredById = request.referredById
            customer.sellerId = request.sellerId
            switches.alsoChanges?.invoke(id)?.let { other ->
                checkNotNull(em.find(Customer::class.java, other)).invoiceTotal += BigDecimal.ONE
            }
            audit.recordChange(outbox, "sales", "Customer", AuditKind.UPDATE, id.toString())
        }
    }

    fun deleteCustomer(id: UUID) {
        switches.beforeDelete?.invoke(id)
        unitOfWork.run { outbox ->
            em.remove(checkNotNull(em.find(Customer::class.java, id)))
            audit.recordChange(outbox, "sales", "Customer", AuditKind.DELETE, id.toString())
        }
    }

    fun deleteDeal(id: UUID) =
        unitOfWork.run { outbox ->
            em.remove(checkNotNull(em.find(Deal::class.java, id)))
            audit.recordChange(outbox, "sales", "Deal", AuditKind.DELETE, id.toString())
        }

    fun createProject(request: CreateProject): UUID {
        val id =
            unitOfWork.run { _ ->
                val id = ids.next()
                em.persist(Project(id, request.title))
                id
            }
        switches.adoptedBy?.let { owner ->
            unitOfWork.run { _ -> checkNotNull(em.find(Project::class.java, id)).ownerUserId = owner }
        }
        return id
    }

    fun updateProject(
        id: UUID,
        request: CreateProject,
    ) = unitOfWork.run { outbox ->
        checkNotNull(em.find(Project::class.java, id)).title = request.title
        audit.recordChange(outbox, "sales", "Project", AuditKind.UPDATE, id.toString())
    }

    fun deleteProject(id: UUID) {
        switches.beforeDelete?.invoke(id)
        unitOfWork.run { outbox ->
            val project = checkNotNull(em.find(Project::class.java, id))
            if (project.title == "locked") throw PlatformException(PlatformErrors.FORBIDDEN, "The project is locked.")
            em.remove(project)
            switches.afterDelete?.let {
                em.flush()
                it(id)
            }
            audit.recordChange(outbox, "sales", "Project", AuditKind.DELETE, id.toString())
        }
    }

    fun createInvoice(request: CreateInvoice): UUID =
        unitOfWork.run { _ ->
            switches.before?.invoke(request.number)
            val id = ids.next()
            em.persist(
                Invoice(
                    id,
                    request.customerId,
                    request.number,
                    request.total,
                    request.issuedOn,
                    request.paidAt,
                    request.sellerId,
                    Terms(Discount(request.discountRate ?: BigDecimal.ZERO)),
                ),
            )
            // Keeps data of the database right in the same unit of work: it runs during a load too.
            val customer = checkNotNull(em.find(Customer::class.java, request.customerId))
            customer.invoiceTotal += request.total
            id
        }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class SalesApp {
    @Bean
    open fun switches(): Switches = Switches()

    // The jobs need a list of tenants to start; no tenants module is installed here.
    @Bean
    open fun activeTenants(): ActiveTenantList = ActiveTenantList { emptyList() }

    @Bean
    @Suppress("LongParameterList")
    open fun salesUseCases(
        unitOfWork: UnitOfWork,
        entityManagerFactory: jakarta.persistence.EntityManagerFactory,
        ids: IdGenerator,
        mail: MailSender,
        jobs: JobStarter,
        writer: OutboxWriter,
        events: EventEnvelopeFactory,
        switches: Switches,
        audit: AuditTrail,
    ): SalesUseCases =
        SalesUseCases(
            unitOfWork,
            org.springframework.orm.jpa.SharedEntityManagerCreator
                .createSharedEntityManager(entityManagerFactory),
            ids,
            mail,
            jobs,
            writer,
            events,
            switches,
            audit,
        )

    @Bean
    open fun customerWriter(
        sales: SalesUseCases,
        switches: Switches,
        environment: Environment,
    ): LoadWriter<CreateCustomer> =
        LoadWriter(
            "sales",
            "Customer",
            Customer::class,
            CreateCustomer::class,
            create = { request: CreateCustomer, _: LoadRecord -> sales.createCustomer(request) },
            rebuild = {
                switches.rebuilding?.invoke()
                switches.rebuilt++
            },
            update =
                { request: CreateCustomer, record: LoadRecord -> sales.updateCustomer(record.id, request) }
                    .takeIf { environment.getProperty("sales.updates") != "false" },
            delete = sales::deleteCustomer,
            // A module that keeps two items of its own for every customer, whatever the old row says.
            parts =
                if (environment.getProperty("sales.parts") == "true") {
                    val items = listOf(2, 3).map { mapOf("qty" to BigDecimal(it)) }
                    listOf(LoadPart("profile", listOf("qty")) { ids -> ids.associateWith { items } })
                } else {
                    emptyList()
                },
        )

    @Bean
    open fun invoiceWriter(
        sales: SalesUseCases,
        environment: Environment,
    ): LoadWriter<CreateInvoice> =
        LoadWriter(
            "sales",
            "Invoice",
            Invoice::class,
            CreateInvoice::class,
            create = { request: CreateInvoice, record: LoadRecord ->
                // What an ordinary create refuses and a load may keep; and a rule that no writer names.
                if (request.total.signum() < 0) record.mark("Sales.Invoices.NegativeTotal", "total")
                if (request.total > BigDecimal(1_000_000)) record.mark("Sales.Invoices.TooLarge", "total")
                if (record.refersToErased("customerId")) record.mark("Sales.Invoices.CustomerErased", "customerId")
                // Nothing to write; and a code that the writer does not name.
                if (request.total.signum() == 0) {
                    record.leaveOut(if (request.number == "INV-2") "Sales.Invoices.Empty" else "Sales.Invoices.NothingToBill")
                }
                sales.createInvoice(request)
            },
            mayMark = listOf("Sales.Invoices.NegativeTotal", "Sales.Invoices.CustomerErased"),
            resolvesErased = if (environment.getProperty("sales.resolvesErased") == "true") listOf("customerId") else emptyList(),
            mayLeaveOut = listOf("Sales.Invoices.NothingToBill"),
            asStored = mapOf("number" to { number: String -> number.replace(".", "") }),
        )

    @Bean
    open fun dealWriter(sales: SalesUseCases): LoadWriter<CreateDeal> =
        LoadWriter(
            "sales",
            "Deal",
            Deal::class,
            CreateDeal::class,
            create = { request: CreateDeal, _: LoadRecord -> sales.createDeal(request) },
            delete = { sales.deleteDeal(it) },
        )

    @Bean
    open fun projectWriter(sales: SalesUseCases): LoadWriter<CreateProject> =
        LoadWriter(
            "sales",
            "Project",
            Project::class,
            CreateProject::class,
            create = { request: CreateProject, _: LoadRecord -> sales.createProject(request) },
            update = { request: CreateProject, record: LoadRecord -> sales.updateProject(record.id, request) },
            delete = { sales.deleteProject(it) },
        )

    @Bean
    open fun invoiceNumbers(): LoadSeries = LoadSeries("Sales.Invoice", "number") { year -> year?.let { "sales.line:$it" } ?: "sales.line" }

    @Bean
    open fun users(): Users = Users()

    // The invoices have files, as the module of a record registers them.
    @Bean
    open fun invoiceFiles(): RecordWithFiles = RecordWithFiles(Invoice::class.java, "Sales.Invoice") { (it as Invoice).id }

    @Bean
    open fun customerSoftDelete(): SoftDeleteTarget<Customer> = SoftDeleteTarget(Customer::class.java, "sales", "Customer")

    @Bean
    open fun customerSync(): JobRegistration = JobRegistration("Sales.Customers.Sync") { }
}
