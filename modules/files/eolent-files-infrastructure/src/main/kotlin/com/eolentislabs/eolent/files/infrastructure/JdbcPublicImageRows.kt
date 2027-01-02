package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.files.application.PublicImage
import com.eolentislabs.eolent.files.application.PublicImageRows
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** The publications on PostgreSQL and MySQL. The writes join the transaction of the caller's unit of work. */
public class JdbcPublicImageRows(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : PublicImageRows {
    // By the token alone: an anonymous request names no tenant. The token is 128 random bits and compared as bytes.
    override fun findByToken(token: String): PublicImage? =
        jdbc
            .sql("$SELECT where token = ?")
            .params(listOf<Any>(token))
            .query { rs, _ -> image(rs) }
            .optional()
            .orElse(null)
            ?.takeIf { it.token == token }

    override fun findByFiles(
        tenantId: UUID,
        fileIds: Collection<UUID>,
    ): List<PublicImage> =
        if (fileIds.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql("$SELECT where tenant_id = ? and file_id in (${fileIds.joinToString(",") { "?" }})")
                .params(listOf(vendor.uuid(tenantId)) + fileIds.map { vendor.uuid(it) })
                .query { rs, _ -> image(rs) }
                .list()
        }

    override fun findToEnd(
        tenantId: UUID,
        fileIds: Collection<UUID>,
    ): List<PublicImage> =
        if (fileIds.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql("$SELECT where tenant_id = ? and file_id in (${fileIds.joinToString(",") { "?" }}) for update")
                .params(listOf(vendor.uuid(tenantId)) + fileIds.map { vendor.uuid(it) })
                .query { rs, _ -> image(rs) }
                .list()
        }

    override fun publish(image: PublicImage) {
        jdbc
            .sql(
                "insert into eolent_public_images (token, tenant_id, file_id, owner_type, owner_id, storage_key, content_type, size) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    image.token,
                    vendor.uuid(image.tenantId),
                    vendor.uuid(image.fileId),
                    image.ownerType,
                    image.ownerId,
                    image.storageKey,
                    image.contentType,
                    image.size,
                ),
            ).update()
        jdbc
            .sql("insert into eolent_file_contents (storage_key, removed_at) values (?, null)")
            .params(listOf<Any>(image.storageKey))
            .update()
    }

    override fun end(
        image: PublicImage,
        at: Instant,
    ) {
        jdbc.sql("delete from eolent_public_images where token = ?").params(listOf<Any>(image.token)).update()
        jdbc
            .sql("update eolent_file_contents set removed_at = ? where storage_key = ?")
            .params(listOf(vendor.instant(at), image.storageKey))
            .update()
    }

    private fun image(rs: ResultSet): PublicImage =
        PublicImage(
            token = rs.getString("token"),
            tenantId = checkNotNull(vendor.uuid(rs, "tenant_id")),
            fileId = checkNotNull(vendor.uuid(rs, "file_id")),
            ownerType = rs.getString("owner_type"),
            ownerId = rs.getString("owner_id"),
            storageKey = rs.getString("storage_key"),
            contentType = rs.getString("content_type"),
            size = rs.getLong("size"),
        )

    private companion object {
        const val SELECT =
            "select token, tenant_id, file_id, owner_type, owner_id, storage_key, content_type, size from eolent_public_images"
    }
}
