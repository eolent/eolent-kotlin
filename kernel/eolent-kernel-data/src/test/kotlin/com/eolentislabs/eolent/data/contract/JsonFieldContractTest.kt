package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The shared data contract of JSON fields: the database keeps the value, whatever it does with the text. */
@SpringBootTest(classes = [ContractApp::class])
class JsonFieldContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val jdbc: JdbcTemplate,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant, block)

        private fun save(value: JsonField?): ContractShape =
            inTenant { unitOfWork.run { ContractShape(ids.next(), value).also(em::persist) } }

        private fun read(shape: ContractShape): ContractShape = inTenant { unitOfWork.run { em.find(ContractShape::class.java, shape.id) } }

        @Test
        fun `a value is read back as it was, whatever the order and the form of its numbers`() {
            val value =
                JsonField.parse(
                    """{"zulu":1.0,"a":[true,null,"é 😀 \" \\ \n",{"deep":{}}],"whole":9007199254740992,""" +
                        """"big":1e300,"small":0.1,"negative":-2.5e-7,"long name of a member":""}""",
                )
            assertEquals(value, read(save(value)).attributes)
        }

        @Test
        fun `no value stays none, and an empty object stays one`() {
            assertNull(read(save(null)).attributes)
            assertEquals(JsonField.parse("{}"), read(save(JsonField.parse("{}"))).attributes)
        }

        @Test
        fun `the longest and deepest value is kept`() {
            val long = JsonField.parse("""{"a":"${"x".repeat(JsonField.MAX_LENGTH - 8)}"}""")
            assertEquals(JsonField.MAX_LENGTH, long.text.length)
            assertEquals(long, read(save(long)).attributes)
            val levels = JsonField.MAX_DEPTH - 1
            val deep = JsonField.parse("""{"a":${"[".repeat(levels)}${"]".repeat(levels)}}""")
            assertEquals(deep, read(save(deep)).attributes)
        }

        @Test
        fun `a new value replaces the whole one, and an equal one changes nothing`() {
            val shape = save(JsonField.parse("""{"colour":"red","size":1}"""))
            inTenant {
                unitOfWork.run {
                    em.find(ContractShape::class.java, shape.id).attributes =
                        JsonField.parse("""{"size":1,"colour":"red"}""")
                }
            }
            assertEquals(0L, read(shape).version)
            inTenant {
                unitOfWork.run {
                    em
                        .find(
                            ContractShape::class.java,
                            shape.id,
                        ).attributes = JsonField.parse("""{"colour":"blue"}""")
                }
            }
            assertEquals(JsonField.parse("""{"colour":"blue"}"""), read(shape).attributes)
            assertEquals(1L, read(shape).version)
            inTenant { unitOfWork.run { em.find(ContractShape::class.java, shape.id).attributes = null } }
            assertNull(read(shape).attributes)
        }

        @Test
        fun `the column is of the JSON type of the database`() {
            val type =
                jdbc.queryForObject(
                    "select data_type from information_schema.columns where table_name = 'contract_shape' and column_name = 'attributes'",
                    String::class.java,
                )
            assertEquals(if (ContractDatabase.isMySql) "json" else "jsonb", type)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
