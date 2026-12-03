package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.settings.SettingKey
import com.eolentislabs.eolent.kernel.settings.SettingStore
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

/**
 * The setting values in `eolent_setting`, as JSON text, one row per setting and level. A level without a tenant or a
 * user stores the nil UUID in its place. Plain JDBC: a write commits on its own unless a transaction is active.
 */
public class JdbcSettingStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val clock: Clock = Clock.systemUTC(),
) : SettingStore {
    private val json = JsonMapper.builder().build()

    override fun get(key: SettingKey): JsonNode? =
        jdbc
            .sql("select value_json from eolent_setting where name = ? and level = ? and tenant_id = ? and user_id = ?")
            .params(where(key))
            .query { rs, _ -> rs.getString(1) }
            .optional()
            .orElse(null)
            ?.let(json::readTree)

    override fun set(
        key: SettingKey,
        value: JsonNode,
    ) {
        val sql =
            when (vendor) {
                SqlVendor.POSTGRESQL -> {
                    "insert into eolent_setting (name, level, tenant_id, user_id, value_json, updated_at) values (?, ?, ?, ?, ?, ?) " +
                        "on conflict (name, level, tenant_id, user_id) do update set value_json = excluded.value_json, " +
                        "updated_at = excluded.updated_at"
                }

                // The row alias, not VALUES(), which MySQL deprecated in this place.
                SqlVendor.MYSQL -> {
                    "insert into eolent_setting (name, level, tenant_id, user_id, value_json, updated_at) values (?, ?, ?, ?, ?, ?) " +
                        "as written on duplicate key update value_json = written.value_json, updated_at = written.updated_at"
                }
            }
        jdbc.sql(sql).params(where(key) + listOf(json.writeValueAsString(value), vendor.instant(clock.instant()))).update()
    }

    override fun remove(key: SettingKey) {
        jdbc
            .sql("delete from eolent_setting where name = ? and level = ? and tenant_id = ? and user_id = ?")
            .params(where(key))
            .update()
    }

    private fun where(key: SettingKey): List<Any?> =
        listOf(key.name, key.level.name.lowercase(), vendor.uuid(key.tenantId ?: NONE), vendor.uuid(key.userId ?: NONE))

    private companion object {
        val NONE: UUID = UUID(0, 0)
    }
}
