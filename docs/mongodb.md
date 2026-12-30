# MongoDB

MongoDB **beside** the relational data of an application, for content and documents. Every call of a collection is limited to the current tenant. Contract: [spec/mongodb.md](https://github.com/eolent/eolent/blob/main/spec/mongodb.md). Your entities stay in the relational database; there are no screens and no operations here.

## Set up

Add the artifact to the host, and to the infrastructure layer of the module that uses it (the catalog of a new application has `libs.eolent.mongodb`):

```kotlin
implementation(libs.eolent.mongodb)
```

```properties
eolent.mongodb.uri=mongodb://db.example.com/?tls=true
eolent.mongodb.database=content
```

The connection string is a secret: keep it where you keep the database's (environment `EOLENT_MONGODB_URI`). With the `production` or `prod` profile it needs TLS. `GET /health/ready` answers `mongodb_unreachable` while the server does not answer; the application starts all the same.

## Use

```kotlin
class Articles(private val collections: TenantCollections) {
    private val articles get() = collections.collection("cms_articles")

    fun add(title: String): UUID = articles.insert(Document("title", title))

    fun titled(title: String): List<Document> = articles.find(Filters.eq("title", title))
}
```

- The collection writes `tenantId` and the `_id` (a UUIDv7). Without a tenant every call throws `TenantRequiredException`; a job or an event handler works in one tenant (`TenantContext.inTenant`).
- An update may not touch `tenantId`; `$where` and `$function` are refused; an aggregation may use only the stages of the contract (no `$lookup`, `$unionWith`, `$out`, `$merge`).
- `createIndex` puts `tenantId` first, so a unique index is unique within a tenant.
- No audit entries, no soft delete, no events. Erasure, export and backup of these documents are yours.

## Two databases are not one transaction

Do not write a relational change and a document and expect both or neither. Publish an event with the relational change and let a handler write the document; the handler must be safe to run again.

## Prove the isolation of your collections

```kotlin
TenantIsolationCheck.run(collections, "cms_articles") { Document("title", "t") }
```

## The build check

The driver's client, database and collection are not on the compile classpath of a module that uses `eolent-mongodb`, and `check` of a generated application fails when a module's layer declares a MongoDB library of its own. It guards against a mistake; it is not a security boundary.

## Licences

The MongoDB Java driver is Apache-2.0. The MongoDB server is under the SSPL: Eolent does not ship it; you connect to yours.
