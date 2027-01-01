package com.eolentislabs.eolent.mongodb

import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.BsonValue

/** What may be in a filter, an update and a pipeline. A stage is allowed by name, never refused by name. */
internal object TenantGuard {
    private val serverCode = setOf("\$where", "\$function", "\$accumulator")

    private val stages =
        setOf(
            "\$match",
            "\$project",
            "\$addFields",
            "\$set",
            "\$unset",
            "\$group",
            "\$sort",
            "\$skip",
            "\$limit",
            "\$unwind",
            "\$count",
            "\$replaceRoot",
            "\$replaceWith",
            "\$facet",
            "\$bucket",
            "\$bucketAuto",
            "\$sortByCount",
            "\$sample",
            "\$redact",
        )

    fun noServerCode(value: BsonValue) {
        if (value is BsonDocument) {
            value.forEach { (name, inner) ->
                if (name in serverCode) refuse("$name runs code on the server and is not allowed.")
                noServerCode(inner)
            }
        } else if (value is BsonArray) {
            value.forEach(::noServerCode)
        }
    }

    fun update(update: BsonDocument) {
        if (update.isEmpty()) refuse("An update is a document of update operators.")
        noServerCode(update)
        update.forEach { (operator, fields) ->
            if (!operator.startsWith('$') || fields !is BsonDocument) refuse("An update is a document of update operators.")
            fields.forEach { (field, value) ->
                val renamedTo = (value as? BsonString)?.value?.takeIf { operator == "\$rename" }
                if (isTenantPath(field) || (renamedTo != null && isTenantPath(renamedTo))) {
                    refuse("An update must not write, remove or rename $TENANT_FIELD.")
                }
            }
        }
    }

    fun pipeline(pipeline: List<BsonDocument>) {
        pipeline.forEach { stage ->
            val name = stage.keys.singleOrNull()
            if (name == null || name !in stages) {
                refuse("The stage ${name ?: stage.keys} is not allowed: it could read or write outside the tenant's documents.")
            }
            val body = stage.getValue(name)
            noServerCode(body)
            if (name == "\$facet") facets(body)
        }
    }

    private fun facets(body: BsonValue) {
        val facets = body as? BsonDocument ?: refuse("\$facet takes a document of pipelines.")
        facets.values.forEach { facet ->
            val inner = facet as? BsonArray ?: refuse("\$facet takes a document of pipelines.")
            pipeline(inner.map { it as? BsonDocument ?: refuse("A stage is a document.") })
        }
    }

    private fun isTenantPath(path: String): Boolean = path == TENANT_FIELD || path.startsWith("$TENANT_FIELD.")

    private fun refuse(message: String): Nothing = throw TenantCollectionRefusedException(message)
}
