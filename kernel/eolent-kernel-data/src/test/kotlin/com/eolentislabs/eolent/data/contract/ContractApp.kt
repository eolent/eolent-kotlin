package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.DepartmentOwnedEntity
import com.eolentislabs.eolent.data.OwnedFilters
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteFilters
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeletion
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.PrimaryKeyJoinColumn
import jakarta.persistence.SecondaryTable
import jakarta.persistence.Table
import jakarta.persistence.Version
import org.hibernate.annotations.Filter
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.ByteBuffer
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The application of the data contracts: Boot's auto-configuration with Eolent's, on one real database. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
open class ContractApp {
    /** The events of the contract module, as the web layer would provide them. */
    @Bean
    open fun contractEvents(): EventEnvelopeFactory =
        EventEnvelopeFactory(CONTRACT_MODULES, UuidV7Generator(Clock.systemUTC()), Clock.systemUTC())

    /** A deletion handler as a module registers one: the label named like a deleted note's code goes with it. */
    @Bean
    open fun noteDeletions(em: EntityManager): NoteDeletions = NoteDeletions(em)

    @Bean
    open fun orderTarget(): SoftDeleteTarget<ContractOrder> = SoftDeleteTarget(ContractOrder::class.java, "contract", "Order")

    companion object {
        const val NOTE_CREATED = "contract.note.created"

        val CONTRACT_MODULES: ModuleSet =
            ModuleSet.of(
                listOf(
                    ManifestReader.read(
                        """
                        {
                          "manifestVersion": "0.2", "name": "contract", "version": "1.0.0",
                          "permissions": [
                            { "name": "Contract.Orders.ReadAll" }, { "name": "Contract.Orders.WriteAll" }
                          ],
                          "entities": [
                            { "name": "Note" },
                            {
                              "name": "Order", "softDelete": true,
                              "recordAccess": {
                                "rule": "person", "readAll": "Contract.Orders.ReadAll", "writeAll": "Contract.Orders.WriteAll"
                              }
                            },
                            { "name": "OrderLine", "linesOf": "Contract.Order" }
                          ],
                          "events": [{ "name": "$NOTE_CREATED", "direction": "publishes", "entity": "Note" }]
                        }
                        """,
                        "contract",
                    ),
                ),
            )
    }
}

/** Removes the label that is named like the code of a note that is deleted, and remembers which notes it was told about. */
open class NoteDeletions(
    private val em: EntityManager,
) : DeletionHandler {
    val seen = CopyOnWriteArrayList<UUID>()

    companion object {
        /** A document with this code makes the handler throw, so its purge fails. */
        const val POISON = "poison"
    }

    /** The soft-deletable documents the handler was told about: a purge only, never a soft delete. */
    val seenDocs = CopyOnWriteArrayList<UUID>()

    override fun deleted(
        deleted: List<Any>,
        outbox: Outbox,
    ) {
        deleted.filterIsInstance<ContractDoc>().forEach {
            check(it.code != POISON) { "a handler that refuses this document" }
            seenDocs += it.id
        }
        for (note in deleted.filterIsInstance<ContractNote>()) {
            seen += note.id
            em
                .createQuery("select l from ContractLabel l where l.name = :name", ContractLabel::class.java)
                .setParameter("name", note.code)
                .resultList
                .forEach(em::remove)
        }
    }
}

/** A counter without a version: lost updates are prevented only by the serializable transaction. */
@Entity
@Table(name = "contract_counter")
open class ContractCounter(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false) open var hits: Int = 0,
) : TenantScopedEntity()

/** A tenant-scoped entity kept in more than its own table: a second table and the table of a collection. */
@Entity
@Table(name = "contract_card")
@SecondaryTable(name = "contract_card_more", pkJoinColumns = [PrimaryKeyJoinColumn(name = "card_id")])
open class ContractCard(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(table = "contract_card_more", nullable = false, length = 50) open var number: String = "",
    @field:ElementCollection
    @field:CollectionTable(name = "contract_card_tag", joinColumns = [JoinColumn(name = "card_id")])
    @field:Column(name = "tag", nullable = false, length = 50)
    open var tags: MutableList<String> = mutableListOf(),
) : TenantScopedEntity()

/** A tenant-scoped entity, as a module declares one. */
@Entity
@Table(name = "contract_note")
open class ContractNote(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var title: String = "",
    @field:Column(nullable = false, length = 50) open var code: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    open var version: Long = 0

    /** What module code cannot do from outside: name a tenant for the row. */
    fun claimTenant(tenant: UUID): ContractNote = apply { tenantId = tenant }
}

/** A soft-deletable, tenant-scoped entity with a unique code (hub spec/soft-delete.md). */
@Entity
@Table(name = "contract_doc")
@Filter(name = SoftDeleteFilters.NAME)
open class ContractDoc(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 50) open var code: String = "",
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : TenantScopedEntity(),
    SoftDeletable {
    @field:Version
    open var version: Long = 0

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()
}

/** A soft-deletable entity that belongs to a person too: the three filters compose. */
@Entity
@Table(name = "contract_parcel")
@Filter(name = SoftDeleteFilters.NAME)
@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Contract.Parcels.ReadAll' in (:held) or owner_user_id = :userId)")
open class ContractParcel(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : PersonOwnedEntity(),
    SoftDeletable {
    override val writeAllPermission: String get() = "Contract.Parcels.WriteAll"

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()
}

/** An entity whose rows belong to a person. */
@Entity
@Table(name = "contract_memo")
@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Contract.Memos.ReadAll' in (:held) or owner_user_id = :userId)")
open class ContractMemo(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : PersonOwnedEntity() {
    override val writeAllPermission: String get() = "Contract.Memos.WriteAll"
}

/** An entity whose rows belong to a department. */
@Entity
@Table(name = "contract_folder")
@Filter(
    name = OwnedFilters.DEPARTMENT,
    condition = "(:system = true or 'Contract.Folders.ReadAll' in (:held) or department_id in (:departmentIds))",
)
open class ContractFolder(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var title: String = "",
) : DepartmentOwnedEntity() {
    override val writeAllPermission: String get() = "Contract.Folders.WriteAll"
}

/** An entity with a JSON field, mapped without an annotation. */
@Entity
@Table(name = "contract_shape")
open class ContractShape(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column open var attributes: JsonField? = null,
) : TenantScopedEntity() {
    @field:Version
    open var version: Long = 0
}

/** An entity that is not tenant-scoped: no tenant needed. */
@Entity
@Table(name = "contract_label")
open class ContractLabel(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var name: String = "",
)

/** The database of this run: -Peolent.db=postgres:18 (or mysql:9.7, ...); one container for every test class. */
object ContractDatabase {
    val image: String = System.getProperty("eolent.db")?.takeIf { it.isNotBlank() } ?: "postgres:18"
    val isMySql: Boolean = image.startsWith("mysql:")

    private val container: JdbcDatabaseContainer<*> by lazy {
        val db: JdbcDatabaseContainer<*> =
            when {
                image.startsWith("postgres:") -> PostgreSQLContainer(image)
                isMySql -> MySQLContainer(image)
                else -> error("Unknown database image $image")
            }
        db.also { it.start() }
    }

    /** A connection of the database's owner, who on MySQL alone may make a trigger. */
    fun owner(): Connection =
        DriverManager.getConnection(container.jdbcUrl, if (isMySql) "root" else container.username, container.password)

    fun register(registry: DynamicPropertyRegistry) {
        registry.add("spring.datasource.url") { container.jdbcUrl }
        registry.add("spring.datasource.username") { container.username }
        registry.add("spring.datasource.password") { container.password }
        registry.add("spring.flyway.locations") { "classpath:db/migration/${if (isMySql) "mysql" else "postgresql"}" }
        registry.add("spring.jpa.open-in-view") { "false" }
        // The contracts drive the dispatcher themselves, with their own clock.
        registry.add("eolent.data.outbox.dispatch") { "false" }
        registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector") { StatementCapture::class.java.name }
    }

    /** An instant as raw JDBC binds it: MySQL keeps instants as datetime(6) in UTC. */
    fun instant(instant: Instant): Any =
        if (isMySql) {
            java.time.LocalDateTime.ofInstant(
                instant,
                java.time.ZoneOffset.UTC,
            )
        } else {
            java.time.OffsetDateTime.ofInstant(instant, java.time.ZoneOffset.UTC)
        }

    /** A UUID as raw JDBC binds it: MySQL keeps UUIDs as binary(16), so the driver needs the bytes. */
    fun bind(uuid: UUID): Any =
        if (isMySql) {
            ByteBuffer
                .allocate(16)
                .putLong(uuid.mostSignificantBits)
                .putLong(uuid.leastSignificantBits)
                .array()
        } else {
            uuid
        }
}

/** The SQL Hibernate sends, for the checks of the generated statements. */
class StatementCapture : StatementInspector {
    override fun inspect(sql: String): String = sql.also { statements += it }

    companion object {
        val statements: MutableList<String> = CopyOnWriteArrayList()
    }
}

/** A document numbered from a gap-free series when it is saved. */
@Entity
@Table(name = "contract_invoice")
open class ContractInvoice(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 100) open var series: String = "",
) : TenantScopedEntity(),
    com.eolentislabs.eolent.kernel.numbering.RequiresNumber {
    @field:Column(length = 50)
    open var number: String? = null

    // Null unless a new invoice asks for a number: an invoice loaded from the database never does.
    @field:jakarta.persistence.Transient
    private var waitingFor: String? = null

    /** A new invoice that waits for the next number of its series. */
    fun numbered(): ContractInvoice = apply { waitingFor = series }

    override val numberSequenceKey: String? get() = waitingFor

    override fun assignNumber(counter: Long) {
        number = "INV-$counter"
        waitingFor = null
    }
}
