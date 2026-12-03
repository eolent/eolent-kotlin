# Getting started

This page takes you from a clone to a running Eolent host on Kotlin and Spring Boot, then shows what your own application needs. There is no project generator for the Kotlin stack yet (it is planned after the first alpha); the sample host, `samples/conformance-host`, is the starting point and the reference.

## 0. What you need

- JDK 25 (`java -version` says 25). The build downloads Gradle itself (`./gradlew`).
- Docker, for the database and the tests.
- `curl` and `jq` for the calls below.

## 1. Run the sample host

The sample is a complete host: the kernel, the platform modules (tenants, identity, audit, localization), and one module of its own, `widgets`. It is a development host: its signing key, its seed users and its database password are public.

```bash
git clone https://github.com/eolent/eolent-kotlin.git && cd eolent-kotlin
docker run -d --name eolent-db -e POSTGRES_USER=eolent -e POSTGRES_PASSWORD=eolent -e POSTGRES_DB=eolent -p 5432:5432 postgres:18
./gradlew :samples:conformance-host:bootJar
EOLENT_SAMPLE_TOKENS_FILE=/tmp/tokens.env java -jar samples/conformance-host/build/libs/conformance-host.jar --server.port=18080
```

It creates its tables at startup and writes a test token for each of its principals to `/tmp/tokens.env`. In a second terminal:

```bash
set -a; . /tmp/tokens.env; set +a
curl -s http://localhost:18080/health/ready
curl -s -H "Authorization: Bearer $EOLENT_TOKEN_TENANT_A" http://localhost:18080/api/v1/me/access | jq
curl -s -X POST -H "Authorization: Bearer $EOLENT_TOKEN_TENANT_A" -H 'Content-Type: application/json' -d '{"name":"First"}' http://localhost:18080/api/v1/widgets | jq
curl -s -H "Authorization: Bearer $EOLENT_TOKEN_TENANT_B" http://localhost:18080/api/v1/widgets | jq '.items | length'
```

Tenant A's widget is not in tenant B's list: every tenant-scoped row carries its tenant, and a query without a tenant fails instead of reading across tenants.

On MySQL instead of PostgreSQL, start the database with the sample's user and database, and point the host at it:

```bash
docker run -d --name eolent-db -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=eolent -e MYSQL_USER=eolent -e MYSQL_PASSWORD=eolent -p 3306:3306 mysql:9.7
EOLENT_DB_URL='jdbc:mysql://localhost:3306/eolent?allowPublicKeyRetrieval=true&useSSL=false' EOLENT_SAMPLE_TOKENS_FILE=/tmp/tokens.env java -jar samples/conformance-host/build/libs/conformance-host.jar --server.port=18080
```

The React kit's sample application runs against this host too: in a checkout of [eolent-react](https://github.com/eolent/eolent-react), after `pnpm install`, run `EOLENT_API_URL=http://localhost:18080 EOLENT_SAMPLE_TOKENS_FILE=/tmp/tokens.env pnpm --filter @eolent/sample-app dev` and open http://localhost:5173.

## 2. Your own application

An Eolent application is a Spring Boot 4.2 application on Spring MVC with the Eolent artifacts on its classpath. They configure themselves (Spring Boot auto-configuration). In `build.gradle.kts`:

```kotlin
dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    implementation("com.eolentislabs.eolent:eolent-kernel-web:0.1.0-alpha.1")
    implementation("com.eolentislabs.eolent:eolent-kernel-data-postgresql:0.1.0-alpha.1")   // or eolent-kernel-data-mysql
    implementation("com.eolentislabs.eolent:eolent-tenants:0.1.0-alpha.1")
    implementation("com.eolentislabs.eolent:eolent-identity:0.1.0-alpha.1")
    implementation("com.eolentislabs.eolent:eolent-audit:0.1.0-alpha.1")
    implementation("com.eolentislabs.eolent:eolent-localization:0.1.0-alpha.1")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // On MySQL, the driver is the application's choice: no Eolent artifact depends on one.
    // runtimeOnly("com.mysql:mysql-connector-j")
}
```

Every `com.eolentislabs.eolent` artifact carries the same version, the one in this repository's `gradle.properties` (`0.1.0-alpha.1` as this page is written); use one version for all of them. The artifacts are on Maven Central from the release of `0.1.0-alpha.1` on. Until then, `./gradlew publishToMavenLocal` in a clone puts them in your local repository (add `mavenLocal()` to your repositories).

### Settings

| Property | What |
|---|---|
| `spring.datasource.*` | your database |
| `eolent.jwt.issuer-uri` (or `jwk-set-uri`) | the identity provider whose tokens the host accepts; `eolent.jwt.secret` instead for a host that signs its own tokens (development) |
| `eolent.jwt.audience` | optional, recommended: a token must name this audience (your provider's project or API id), so a token issued for another application is refused |
| `eolent.list.cursor-key` | a base64 key of 32 bytes for list cursors, the same on every instance; without it each start makes a new one, and cursors end with a restart |
| `eolent.tenants.seed[0].*` | a first tenant created at startup (`id`, `slug`, `name`, `administrator-email`: the invitation of its first administrator) |
| `eolent.identity.bootstrap.host-operators[0].*` | the first host operator (`issuer`, `subject` of their token), created only while there is none |
| `eolent.identity.sign-in.auto-provision` | whether a person with no invitation gets a user with no role (off by default) |
| `spring.threads.virtual.enabled=true` | Spring MVC on virtual threads |

The framework's tables and each platform module's tables are created and migrated at startup, each with its own Flyway history. Your own tables go in your migrations (`spring.flyway.locations`, for example `classpath:db/migration/{vendor}`).

### A module of your own

A module is a manifest plus the code behind it. The manifest sits at `src/main/resources/META-INF/eolent/modules/<name>/module.json` and follows the hub's [module schema](https://github.com/eolent/eolent/blob/main/spec/module.schema.json): its permissions, entities and operations. The sample's [`widgets` manifest](../samples/conformance-host/src/main/resources/META-INF/eolent/modules/widgets/module.json) is a small, complete one. The host checks every manifest at startup and refuses to start when one is wrong.

The code, as in the sample's [`Widgets.kt`](../samples/conformance-host/src/main/kotlin/com/eolentislabs/eolent/samples/conformance/Widgets.kt):

- An entity of a tenant extends `TenantScopedEntity` (JPA): its tenant is set and checked for you.
- Every change runs in `UnitOfWork.run { outbox -> ... }`: one transaction, with the events and audit entries of the change in it.
- A controller method carries `@EolentOperation("<operationId>")` with the manifest's operation id. The request checks (token, tenant, the operation's permission) run before it; a handler that no manifest declares, or an operation that no handler serves, stops the host at startup.
- `@EolentList` on a list operation, `Versions.requireIfMatch` and `Versions.setETag` for optimistic concurrency, `idempotent = true` for `Idempotency-Key`, and `AuditTrail.recordChange` for the audit log.

### Sign-in

The host accepts the access tokens of one OpenID Connect provider (`eolent.jwt.*`). The identity module turns the provider's person into a user of the tenant in the token's `tenant_id` claim: the user already bound to that person, otherwise the invitation of their verified e-mail address. A token without a tenant claim belongs to a host operator. eolent-dotnet's [reference identity provider](https://github.com/eolent/eolent-dotnet/tree/main/deploy/reference-idp) (ZITADEL, local use only) is what this repository's CI signs in with; `samples/conformance-host/check-reference-idp.sh` and `reference-idp.properties` show the settings.

## 3. Checking it

- `GET /openapi/v1.json` describes every operation of the installed modules.
- The hub's [conformance suite](https://github.com/eolent/eolent/tree/main/conformance) runs against any host; [AGENTS.md](../AGENTS.md) shows how it runs against the sample.

## Where next

- [Stability and upgrades](stability.md): what this alpha promises.
- [AGENTS.md](../AGENTS.md): the layout of the repository, the rules, and how the tests run.
- The [specification](https://github.com/eolent/eolent/tree/main/spec): what every Eolent host does, whatever its language.
