package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.AesGcmSecretProtector
import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.SecretColumnCount
import com.eolentislabs.eolent.data.SecretColumnResult
import com.eolentislabs.eolent.data.SecretColumnRows
import com.eolentislabs.eolent.data.SecretKeyRing
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The shared data contract of secret columns (hub spec/settings.md section 2a): paged rewriting, per tenant, on both databases. */
@SpringBootTest(classes = [ContractApp::class])
class SecretColumnContractTest
    @Autowired
    constructor(
        private val dataSource: DataSource,
        private val schema: EolentSchema,
        private val jdbc: JdbcTemplate,
    ) {
        private val keyOne = SecretKeyRing.newKey()
        private val old = RecordSecrets(AesGcmSecretProtector(SecretKeyRing.fromBase64(mapOf("k1" to keyOne), "k1")))
        private val protector =
            AesGcmSecretProtector(SecretKeyRing.fromBase64(mapOf("k1" to keyOne, "k2" to SecretKeyRing.newKey()), "k2"))
        private val secrets = RecordSecrets(protector)
        private val column =
            SecretColumn(
                "contract",
                "Source",
                "password",
                "contract_secret",
                "password",
                tenantColumn = "tenant_id",
                legacyPurposes = listOf("Contract.Legacy"),
            )
        private val tenant = UUID.randomUUID()
        private val other = UUID.randomUUID()

        @BeforeEach
        fun table() {
            jdbc.execute("drop table if exists contract_secret")
            val uuid = if (schema.vendor.folder == "mysql") "binary(16)" else "uuid"
            jdbc.execute("create table contract_secret (id $uuid not null primary key, tenant_id $uuid not null, password varchar(1000))")
        }

        private fun insert(
            of: UUID,
            text: (UUID) -> String?,
        ): UUID {
            val id = UUID.randomUUID()
            jdbc.update(
                "insert into contract_secret (id, tenant_id, password) values (?, ?, ?)",
                schema.vendor.uuid(id),
                schema.vendor.uuid(of),
                text(id),
            )
            return id
        }

        private fun stored(id: UUID): String? =
            jdbc.queryForObject("select password from contract_secret where id = ?", String::class.java, schema.vendor.uuid(id))

        @Test
        fun `old keys and legacy purposes are rewritten page by page, for the named tenant only`() {
            val oldKey = (1..3).map { n -> insert(tenant) { old.protect(column, it, "secret $n") } }
            val legacy = insert(tenant) { protector.protect("Contract.Legacy", "legacy secret") }
            val current = insert(tenant) { secrets.protect(column, it, "current") }
            val empty = insert(tenant) { null }
            val damaged = insert(tenant) { "v1:k2:AAAA" }
            val elsewhere = insert(other) { old.protect(column, it, "theirs") }
            val rows = SecretColumnRows(JdbcClient.create(dataSource), schema.vendor, secrets, batchSize = 2)
            val untouched = stored(current)
            val theirs = stored(elsewhere)
            assertEquals(SecretColumnCount(legacy = 1, unreadable = 1), rows.countLegacy(column))

            assertEquals(SecretColumnResult(rewritten = 4, unreadable = 1), rows.reencrypt(column, tenant))

            oldKey.forEachIndexed { n, id -> assertEquals("secret ${n + 1}", secrets.reveal(column, id, stored(id)!!)) }
            (oldKey + legacy).forEach { assertEquals("v1:k2:", stored(it)!!.take(6)) }
            assertEquals(untouched, stored(current))
            assertNull(stored(empty))
            assertEquals("v1:k2:AAAA", stored(damaged))
            assertEquals(theirs, stored(elsewhere), "another tenant's rows are not touched")
            assertEquals(SecretColumnCount(legacy = 0, unreadable = 1), rows.countLegacy(column))
            // A value copied to another row does not decrypt there.
            assertNull(secrets.reveal(column, current, stored(legacy)!!))
            assertEquals(0, rows.reencrypt(column, tenant).rewritten)
            assertFailsWith<IllegalArgumentException> { rows.reencrypt(column, null) }
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
