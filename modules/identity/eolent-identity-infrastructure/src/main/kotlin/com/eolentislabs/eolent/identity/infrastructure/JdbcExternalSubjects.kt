package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.ExternalSubject
import com.eolentislabs.eolent.identity.application.ExternalSubjects
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.util.UUID

/** The issuers and subjects of users and host operators, read with the tenant named explicitly. */
public class JdbcExternalSubjects(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : ExternalSubjects {
    override fun ofUser(
        tenantId: UUID,
        principalId: UUID,
    ): ExternalSubjects.Found? =
        jdbc
            // A principal of another kind (an agent) is not a user: its grants stay the identity module's.
            .sql("select issuer, subject, status from eolent_identity_principal where tenant_id = ? and id = ? and kind = ?")
            .params(listOf(vendor.uuid(tenantId), vendor.uuid(principalId), Principal.KIND_USER))
            .query { rs, _ -> found(rs, tenantId) }
            .optional()
            .orElse(null)

    override fun ofOperator(operatorId: UUID): ExternalSubjects.Found? =
        jdbc
            .sql("select issuer, subject, status from eolent_identity_host_operator where id = ?")
            .params(listOf(vendor.uuid(operatorId)))
            .query { rs, _ -> found(rs, null) }
            .optional()
            .orElse(null)

    private fun found(
        rs: ResultSet,
        tenantId: UUID?,
    ): ExternalSubjects.Found {
        val issuer = rs.getString("issuer")
        val subject = rs.getString("subject")
        if (issuer == null || subject == null) return ExternalSubjects.Found.Unknown
        val disabled = rs.getString("status") == PrincipalStatus.DISABLED.apiName
        return ExternalSubjects.Found.Known(ExternalSubject(issuer, subject, tenantId), disabled)
    }
}
