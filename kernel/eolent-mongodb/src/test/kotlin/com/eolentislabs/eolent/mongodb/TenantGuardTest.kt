package com.eolentislabs.eolent.mongodb

import org.bson.BsonDocument
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test

class TenantGuardTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "{ \$set: { tenantId: 1 } }",
            "{ \$set: { 'tenantId.x': 1 } }",
            "{ \$unset: { tenantId: '' } }",
            "{ \$rename: { tenantId: 'was' } }",
            "{ \$rename: { title: 'tenantId' } }",
            "{ title: 'a replacement' }",
            "{ }",
        ],
    )
    fun `an update that touches the tenant or is no update is refused`(update: String) {
        assertThrows<TenantCollectionRefusedException> { TenantGuard.update(BsonDocument.parse(update)) }
    }

    @Test
    fun `an update of other fields passes`() {
        TenantGuard.update(BsonDocument.parse("{ \$set: { title: 'x', tenantIdentity: 1 }, \$inc: { views: 1 } }"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{ \$lookup: { from: 'other', localField: 'a', foreignField: 'b', as: 'c' } }",
            "{ \$unionWith: 'other' }",
            "{ \$out: 'other' }",
            "{ \$merge: 'other' }",
            "{ \$graphLookup: { } }",
            "{ \$documents: [] }",
            "{ \$geoNear: { } }",
            "{ \$facet: { a: [ { \$unionWith: 'other' } ] } }",
            "{ \$facet: { a: [ { \$facet: { b: [ { \$out: 'other' } ] } } ] } }",
            "{ \$addFields: { x: { \$function: { body: 'f', args: [], lang: 'js' } } } }",
            "{ \$group: { _id: null, x: { \$accumulator: { } } } }",
            "{ \$match: { \$or: [ { \$where: 'true' } ] } }",
        ],
    )
    fun `a stage that could leave the tenant is refused`(stage: String) {
        assertThrows<TenantCollectionRefusedException> { TenantGuard.pipeline(listOf(BsonDocument.parse(stage))) }
    }

    @Test
    fun `stages over the tenant's documents pass`() {
        TenantGuard.pipeline(
            listOf(BsonDocument.parse("{ \$match: { a: 1 } }"), BsonDocument.parse("{ \$facet: { n: [ { \$count: 'n' } ] } }")),
        )
    }
}
