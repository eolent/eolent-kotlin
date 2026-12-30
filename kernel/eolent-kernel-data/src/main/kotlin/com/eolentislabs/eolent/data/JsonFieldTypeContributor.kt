package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.json.JsonField
import org.hibernate.boot.model.TypeContributions
import org.hibernate.boot.model.TypeContributor
import org.hibernate.dialect.PostgreSQLDialect
import org.hibernate.service.ServiceRegistry
import org.hibernate.type.SqlTypes
import org.hibernate.type.descriptor.WrapperOptions
import org.hibernate.usertype.UserType
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * Maps every [JsonField] property of an entity, without an annotation: `jsonb` in PostgreSQL, `json` in MySQL (hub
 * `spec/api-conventions.md` section 4). The database keeps the value, not the text: both give the members back in an
 * order of their own, so two values are compared as JSON, and nothing is queried inside one. Hibernate finds this class
 * by name.
 */
public class JsonFieldTypeContributor : TypeContributor {
    override fun contribute(
        typeContributions: TypeContributions,
        serviceRegistry: ServiceRegistry,
    ) {
        typeContributions.contributeType(JsonFieldType())
    }
}

private class JsonFieldType : UserType<JsonField> {
    override fun getSqlType(): Int = SqlTypes.JSON

    override fun returnedClass(): Class<JsonField> = JsonField::class.java

    override fun nullSafeGet(
        rows: ResultSet,
        position: Int,
        options: WrapperOptions,
    ): JsonField? = rows.getString(position)?.let(JsonField::parse)

    override fun nullSafeSet(
        statement: PreparedStatement,
        value: JsonField?,
        index: Int,
        options: WrapperOptions,
    ) {
        // PostgreSQL takes a jsonb column only from a parameter of no type of its own.
        val postgresql = options.dialect is PostgreSQLDialect
        if (value == null) {
            statement.setNull(index, if (postgresql) Types.OTHER else Types.VARCHAR)
            return
        }
        // Not acceptable is never saved: an endpoint that did not ask JsonField.check is a mistake of the code.
        check(value.isAcceptable) { "A value that is not a value of a JSON field is not saved: check it with JsonField.check first." }
        if (postgresql) statement.setObject(index, value.text, Types.OTHER) else statement.setString(index, value.text)
    }

    // The value does not change, so the snapshot is the value itself; equal as JSON is equal, so that a database that
    // reorders members makes no change.
    override fun deepCopy(value: JsonField?): JsonField? = value

    override fun isMutable(): Boolean = false
}
