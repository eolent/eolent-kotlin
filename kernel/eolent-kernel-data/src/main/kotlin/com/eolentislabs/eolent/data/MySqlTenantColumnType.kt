package com.eolentislabs.eolent.data

import org.hibernate.boot.model.TypeContributions
import org.hibernate.boot.model.TypeContributor
import org.hibernate.dialect.MySQLDialect
import org.hibernate.engine.jdbc.spi.JdbcServices
import org.hibernate.service.ServiceRegistry
import org.hibernate.type.SqlTypes
import org.hibernate.type.descriptor.sql.internal.DdlTypeImpl

/**
 * The name of the column of [TenantIdType] on MySQL, which has no UUID type. Hibernate asks for it where it writes a
 * table of its own, such as the temporary tables of an entity kept in several tables; without it, an application with
 * such a tenant-scoped entity does not start. Hibernate finds this class by name.
 */
public class MySqlTenantColumnType : TypeContributor {
    override fun contribute(
        typeContributions: TypeContributions,
        serviceRegistry: ServiceRegistry,
    ) {
        val dialect = serviceRegistry.requireService(JdbcServices::class.java).dialect
        if (dialect is MySQLDialect) {
            typeContributions.typeConfiguration.ddlTypeRegistry.addDescriptorIfAbsent(DdlTypeImpl(SqlTypes.UUID, "binary(16)", dialect))
        }
    }
}
