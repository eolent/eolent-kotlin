package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A date and an instant as an entity of `eolent entity add` keeps them. */
@Entity
@Table(name = "contract_date")
open class ContractDate(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(name = "day") open var day: LocalDate? = null,
    @field:Column(name = "moment") open var moment: Instant? = null,
) : TenantScopedEntity()

/**
 * A `date` and a `datetime` keep their value on a JVM away from UTC: written, read back, filtered and sorted through
 * Hibernate, and looked at in the column with plain SQL. Gradle runs it east and west of UTC (build.gradle.kts).
 */
@SpringBootTest(classes = [ContractApp::class])
class DateContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val tenant = UUID.randomUUID()

        // A leap day, the days of the changes of daylight saving in the three zones, and dates before 1970.
        private val days =
            listOf("2024-02-29", "2026-03-08", "2026-03-29", "2026-09-27", "2026-10-25", "2026-11-01", "1969-07-20", "1900-01-01")
                .map(LocalDate::parse)

        @BeforeEach
        fun clear() {
            jdbc.update("delete from contract_date")
        }

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant) { unitOfWork.run { block() } }

        private fun days(): List<LocalDate> =
            inTenant { em.createQuery("select d.day from ContractDate d order by d.day", LocalDate::class.java).resultList }

        private fun found(day: LocalDate): List<LocalDate> =
            inTenant {
                em
                    .createQuery("select d.day from ContractDate d where d.day = :day", LocalDate::class.java)
                    .setParameter("day", day)
                    .resultList
            }

        private fun stored(column: String): List<String> {
            val text = if (ContractDatabase.isMySql) "cast($column as char)" else "cast($column as text)"
            return jdbc.queryForList("select $text from contract_date order by day", String::class.java).map { it.orEmpty() }
        }

        @Test
        fun `the tests run away from UTC`() {
            assertNotEquals(0, TimeZone.getDefault().getOffset(0), "see the user.timezone of the Gradle test tasks")
        }

        @Test
        fun `a date is kept, read back and filtered`() {
            inTenant { days.forEach { em.persist(ContractDate(UUID.randomUUID(), day = it)) } }
            assertEquals(days.sorted().map(LocalDate::toString), stored("day"))
            assertEquals(days.sorted(), days())
            days.forEach { assertEquals(listOf(it), found(it)) }
        }

        @Test
        fun `a date that plain SQL wrote reads as the same date`() {
            days.forEach {
                jdbc.update(
                    "insert into contract_date (id, tenant_id, day) values (?, ?, date '$it')",
                    ContractDatabase.bind(UUID.randomUUID()),
                    ContractDatabase.bind(tenant),
                )
            }
            assertEquals(days.sorted(), days())
            days.forEach { assertEquals(listOf(it), found(it)) }
        }

        @Test
        fun `an instant is kept and stored as UTC`() {
            // Around the changes of daylight saving (an hour skipped, an hour repeated), and before 1970.
            val moments =
                listOf("2026-03-29T01:30:00Z", "2026-10-25T00:30:00.123456Z", "2026-10-25T01:30:00.123456Z", "1969-07-20T20:17:40Z")
                    .map(Instant::parse)
                    .sorted()
            inTenant { moments.forEach { em.persist(ContractDate(UUID.randomUUID(), moment = it)) } }
            val utc = if (ContractDatabase.isMySql) "cast(moment as char)" else "cast(moment at time zone 'UTC' as text)"
            val column =
                jdbc
                    .queryForList("select $utc from contract_date order by moment", String::class.java)
                    .map { it.orEmpty() }
                    .map { if ('.' in it) it.trimEnd('0').removeSuffix(".") else it }
            assertEquals(moments.map { it.toString().removeSuffix("Z").replace('T', ' ') }, column)
            assertEquals(
                moments,
                inTenant { em.createQuery("select d.moment from ContractDate d order by d.moment", Instant::class.java).resultList },
            )
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
