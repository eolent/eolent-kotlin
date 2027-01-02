package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.load.FolderLoadSource
import com.eolentislabs.eolent.load.LoadConfirmation
import com.eolentislabs.eolent.load.LoadKey
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadProgram
import com.eolentislabs.eolent.load.LoadRequest
import com.eolentislabs.eolent.load.LoadResult
import com.eolentislabs.eolent.load.LoadRunnerFactory
import com.eolentislabs.eolent.load.LoadSource
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.orm.jpa.SharedEntityManagerCreator
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

val TENANT_A: UUID = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001")
val TENANT_B: UUID = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002")

const val KEY_TEXT = "ZW9sZW50LWNvbmZvcm1hbmNlLWxvYWQta2V5LTAwMDE="

val KEY: LoadKey = LoadKey.fromBase64(KEY_TEXT)

val MAPPING =
    """
    // Invoices come first here and are loaded second: the references give the order.
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "America/Sao_Paulo",
      "entities": [
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "fields": {
            "customerId": { "ref": "Sales.Customer", "column": "client_id" },
            "number": { "column": "no" },
            "total": { "sum": ["net", "tax"] },
            "issuedOn": { "column": "issued" },
            "paidAt": { "column": "paid" } } },
        { "target": "Sales.Customer", "from": "clients", "key": ["id"],
          "fields": {
            "code": { "column": "code" },
            "name": { "join": ["first", "last"] },
            "note": { "column": "note" } } }
      ] }
    """.trimIndent()

const val CUSTOMERS = 25
const val INVOICES = 30

/** A load program on a database of its own. */
class Host(
    val context: ConfigurableApplicationContext,
    val url: String,
) : AutoCloseable {
    val switches: Switches get() = context.getBean(Switches::class.java)
    val sales: SalesUseCases get() = context.getBean(SalesUseCases::class.java)
    private val em: EntityManager =
        SharedEntityManagerCreator.createSharedEntityManager(context.getBean(EntityManagerFactory::class.java))
    private val jdbc = JdbcClient.create(context.getBean(DataSource::class.java))

    /** The application's entity manager; call it inside a unit of work. */
    val entities: EntityManager get() = em

    fun <T : Any> sql(
        query: String,
        row: (java.sql.ResultSet) -> T,
    ): List<T> =
        jdbc
            .sql(query)
            .query { rs, _ -> row(rs) }
            .list()
            .filterNotNull()

    fun <T> read(
        tenant: UUID = TENANT_A,
        block: (EntityManager) -> T,
    ): T = TenantContext.inTenant(tenant) { context.getBean(UnitOfWork::class.java).run { block(em) } }

    /** A statement about one record on a connection of its own; answers how many rows it changed. */
    fun update(
        statement: String,
        id: UUID,
    ): Int = jdbc.sql(statement).params(listOf(bind(id))).update()

    /** Many rows of one statement, past the run. */
    fun insert(
        statement: String,
        rows: List<List<Any?>>,
    ) {
        JdbcTemplate(context.getBean(DataSource::class.java)).batchUpdate(statement, rows.map { it.toTypedArray() })
    }

    fun execute(statement: String) {
        jdbc.sql(statement).update()
    }

    fun count(table: String): Int = jdbc.sql("select count(*) from $table").query(Int::class.java).single()

    fun <T : Any> column(
        sql: String,
        type: Class<T>,
    ): List<T> =
        jdbc
            .sql(sql)
            .query(type)
            .list()
            .filterNotNull()

    fun customers(tenant: UUID = TENANT_A): List<Customer> =
        read(tenant) { it.createQuery("select c from Customer c", Customer::class.java).resultList }

    fun invoices(tenant: UUID = TENANT_A): List<Invoice> =
        read(tenant) { it.createQuery("select i from Invoice i", Invoice::class.java).resultList }

    /** Everything a run writes that must be the same whenever the same data is loaded with the same key. */
    fun state(tenant: UUID = TENANT_A): List<String> {
        val records =
            customers(tenant).map { "customer ${it.id} ${it.code} ${it.name} ${it.note} ${money(it.invoiceTotal)}" } +
                invoices(tenant).map {
                    "invoice ${it.id} ${it.customerId} ${it.number} ${money(it.total)} ${it.issuedOn} ${it.paidAt}"
                }
        val map =
            jdbc
                .sql("select entity, legacy_id, new_id, hash, state from eolent_load_map where tenant_id = ?")
                .params(listOf(bind(tenant)))
                .query { rs, _ ->
                    "map ${rs.getString(1)} ${rs.getString(2)} ${uuid(rs.getObject(3))} ${rs.getString(4)} ${rs.getString(5)}"
                }.list()
        return (records + map).sorted()
    }

    fun mapVersion(legacyId: String): String? =
        jdbc
            .sql("select version from eolent_load_map where legacy_id = ?")
            .params(listOf(legacyId))
            .query(String::class.java)
            .single()

    fun bind(id: UUID): Any =
        if (LoadDatabase.isMySql) {
            java.nio.ByteBuffer
                .allocate(16)
                .putLong(id.mostSignificantBits)
                .putLong(id.leastSignificantBits)
                .array()
        } else {
            id
        }

    fun uuid(value: Any): UUID =
        when (value) {
            is UUID -> {
                value
            }

            else -> {
                java.nio.ByteBuffer
                    .wrap(value as ByteArray)
                    .let { UUID(it.long, it.long) }
            }
        }

    private fun money(value: BigDecimal): String = value.setScale(2).toPlainString()

    /** The envelopes in the outbox. */
    fun events(): List<JsonNode> = column("select json from eolent_outbox", String::class.java).map { JsonMapper().readTree(it) }

    /** The number of records that the load entries of an entity counted. */
    fun counted(entity: String): Int =
        events()
            .map { it.get("data") }
            .filter { it.get("action")?.asString() == "load" && it.get("resource").get("type").asString() == entity }
            .sumOf { it.get("count").asInt() }

    override fun close() = context.close()
}

/** What the contracts of the load share: applications, the folder of the old data and the run. */
abstract class LoadHarness {
    @TempDir
    lateinit var folder: Path

    // Where the files module of the applications keeps its content.
    @TempDir
    lateinit var stored: Path

    private val hosts = mutableListOf<Host>()

    @AfterEach
    fun closeHosts() = hosts.forEach(Host::close)

    fun host(
        url: String? = null,
        properties: Map<String, String> = emptyMap(),
        extra: List<Class<*>> = emptyList(),
    ): Host {
        val database = url ?: LoadDatabase.create()
        val settings =
            mapOf(
                "spring.datasource.url" to database,
                "spring.datasource.username" to LoadDatabase.user,
                "spring.datasource.password" to LoadDatabase.password,
                "spring.datasource.hikari.maximum-pool-size" to "6",
                "spring.jpa.hibernate.ddl-auto" to "none",
                "spring.jpa.open-in-view" to "false",
                "spring.flyway.locations" to "classpath:db/migration/${if (LoadDatabase.isMySql) "mysql" else "postgresql"}",
                "spring.main.banner-mode" to "off",
                "eolent.files.folder" to stored.toString(),
            ) + properties
        val context =
            LoadProgram
                .application(SalesApp::class.java, *extra.toTypedArray())
                .run(*settings.map { "--${it.key}=${it.value}" }.toTypedArray())
        return Host(context, database).also(hosts::add)
    }

    fun write(
        table: String,
        rows: List<Map<String, Any?>>,
    ) {
        Files.writeString(folder.resolve("$table.json"), JsonMapper().writeValueAsString(rows))
    }

    fun writeSample() {
        write("clients", clients())
        write("bills", bills())
    }

    fun run(
        host: Host,
        tenant: UUID = TENANT_A,
        key: LoadKey = KEY,
        mapping: String = MAPPING,
        batchSize: Int = 10,
        source: LoadSource = FolderLoadSource(folder),
        usersFile: Path? = null,
        overwrite: Set<String> = emptySet(),
        deleteGone: Boolean = false,
        confirm: ((LoadConfirmation) -> Boolean)? = null,
        retention: Duration? = null,
    ): LoadResult =
        host.context
            .getBean(LoadRunnerFactory::class.java)
            .runner()
            .run(
                LoadRequest(
                    LoadMapping.parse(mapping),
                    source,
                    tenant,
                    key,
                    batchSize,
                    usersFile,
                    overwrite,
                    deleteGone,
                    confirm,
                    historyRetention = retention,
                    mappingFolder = folder,
                ),
            )

    fun clients(count: Int = CUSTOMERS): MutableList<MutableMap<String, Any?>> =
        (1..count)
            .map { i ->
                mutableMapOf<String, Any?>(
                    "id" to i,
                    "code" to "C%03d".format(i),
                    "first" to "Jana",
                    "last" to "Novakova-$i",
                    "note" to if (i % 2 == 0) "  " else "note-$i",
                )
            }.toMutableList()

    fun bills(count: Int = INVOICES): MutableList<MutableMap<String, Any?>> =
        (1..count)
            .map { i ->
                mutableMapOf<String, Any?>(
                    "id" to i,
                    "client_id" to (i % 5) + 1,
                    "no" to "INV-$i",
                    "net" to BigDecimal("100.50") + i.toBigDecimal(),
                    "tax" to "0.25",
                    "issued" to "2024-03-05",
                    "paid" to "2024-03-06T10:00:00",
                )
            }.toMutableList()
}
