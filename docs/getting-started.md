# Getting started

This page takes you from nothing to an Eolent application of your own on Kotlin and Spring Boot, built from the artifacts on Maven Central (group `com.eolentislabs.eolent`). Section 1 shows a finished host first, the sample of this repository; skip it if you want to start your own straight away. Section 2 makes an application with the `eolent` command line, which writes the project, its modules, entities and web screens for you; section 3 onward shows the files a host is made of, written by hand, so that you know what the command line writes and can change it.

The version on this page is `0.2.0-alpha.19`. Every `com.eolentislabs.eolent` artifact of a release carries the same version (this page names the last one on Maven Central; `gradle.properties` of this repository can be a release ahead); use one version for all of them.

## 0. What you need

- A JDK 25 installed. It does not have to be your default Java: the launcher below runs on any `java` from JDK 11 on and finds an installed JDK 25 by itself (`java Eolent.java java-home` prints which one; `EOLENT_JAVA_HOME` chooses another). Without one it says what to install, for example `brew install openjdk@25`, which leaves the default Java as it is.
- Docker, for the database.
- Node.js 22.18 or newer, for the web project of section 2.
- For section 2b only, Gradle 9.9 once, to create the project's wrapper (`gradle --version`); an application made by `eolent new` brings its wrapper. Without it, install it from https://gradle.org/install (or `sdk install gradle 9.9.3`, `brew install gradle`).
- `curl`, `jq` and `openssl` for the calls below.

## 1. See it working: the sample host

The sample, `samples/conformance-host`, is a complete host: the kernel, the platform modules (tenants, identity, audit, localization) and a module of its own, `widgets`. It is a development host: its signing key, its seed users and its database password are public. It runs from a clone of this repository:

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

## 2. A new application with the command line

The command line is one jar on Maven Central, `com.eolentislabs.eolent:eolent-cli`, started by a launcher: a single Java source file, `Eolent.java`, that downloads the jar once into `~/.eolent/cli/<version>/`, checks its SHA-256 against the one pinned in the launcher's own source, and runs it. This repository's copy, [`cli/launcher/Eolent.java`](../cli/launcher/Eolent.java), has placeholders instead of a pin and starts nothing; fill them in with the version and the SHA-256 of that version's jar (for `0.2.0-alpha.19`, `4ad93d02dd28eab8d42abfbd7a74c73d3372a9f802996cb881018b4124b658cf`, the hash in the summary of its release run):

```bash
mkdir tickets && cd tickets
curl -fsSL https://raw.githubusercontent.com/eolent/eolent-kotlin/v0.2.0-alpha.19/cli/launcher/Eolent.java \
  | sed -e 's/{{Version}}/0.2.0-alpha.19/' -e 's/{{Sha256}}/4ad93d02dd28eab8d42abfbd7a74c73d3372a9f802996cb881018b4124b658cf/' > /tmp/Eolent.java
java /tmp/Eolent.java new Tickets --here            # PostgreSQL; --database mysql for MySQL
```

With Claude Code, the [Eolent plugin](https://github.com/eolent/eolent-claude-plugin) carries a pinned copy of the launcher and runs these steps for you, on Kotlin or on .NET.

`eolent new` writes a Gradle application with the platform modules, development settings, a test on a real database, the deployment kit, `AGENTS.md` and `.mcp.json`, and its own pinned copy of the launcher, `eolent/Eolent.java`; from then on, use that one:

### The deployment mode

`eolent new` makes a **`single`** application by default (`--tenancy single`): one organisation, one built-in tenant, no tenants module and no host operators. Every request runs in that tenant, so tokens need no `tenant_id` claim, and the first administrators are the addresses of `eolent.identity.bootstrap.tenant-administrators` (`deploy/.env`), invited at the first start. Entities are tenant-scoped all the same, as the specification's [ADR 0017](https://github.com/eolent/eolent/blob/main/docs/adr/0017-single-and-multi-tenant-deployments.md) promises that such an application can later become `multi`. A platform that serves many customers, each a tenant, with host operators who create them, is `eolent new <Name> --tenancy multi`; `eolent.json` records the mode, and the generated `AGENTS.md`, `README.md` and `DEPLOYMENT.md` describe the one you chose. The rest of this guide shows `multi`, which the sample host and section 2b are: where it matters, a `single` application leaves out the tenants module, the tenant seeds and the host operators.

```bash
java eolent/Eolent.java web add --auth own   # the web project, signing in with the host's own tokens (Node.js 22.18 or newer)
java eolent/Eolent.java module add Tracking --entity Ticket --field title:string:required --ui
docker compose up -d                         # the development database
# Gradle on a JDK 25; when java-home fails, nothing after it runs
JAVA_HOME="$(java eolent/Eolent.java java-home)" && export JAVA_HOME && ./gradlew bootRun --args='--spring.profiles.active=dev'
```

In PowerShell, set it with `$jdk = java eolent/Eolent.java java-home; if ($LASTEXITCODE -ne 0) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue; throw 'java-home failed: install a JDK 25 (see the message above), then run this again' }; $env:JAVA_HOME = $jdk` instead. When `java-home` fails it says what to install; do not run `./gradlew` with another Java then.

The host listens on port 8081 and prints a development token for the seeded administrator (`DEV TOKEN admin@tickets.example: ...`); `cd web && npm install && npm run dev` installs the web project's dependencies (the first time) and serves the screens on http://localhost:5173. Every command takes `--dry-run` (shows what it would write) and `--json`, and never overwrites a file; `java eolent/Eolent.java help` lists them, `eolent mcp` is the MCP server for coding agents, and `eolent login <Console address>` then `eolent deploy` puts the application online at a hosting Console (`eolent deploy --dry-run` shows the plan; a secret's value is read from an environment variable, never from an argument). The application's `AGENTS.md` says how to run it, sign in at an identity provider and add more.

For a database that another application keeps using, [database first](database-first.md) goes from that database to screens with sign-in.

## 2b. A new application by hand

The rest of this page writes an application without the command line, file by file. An Eolent application is a Spring Boot 4.2 application on Spring MVC with the Eolent artifacts on its classpath; they configure themselves. In an empty folder `tickets`:

`settings.gradle.kts`:

```kotlin
rootProject.name = "tickets"
```

`build.gradle.kts`:

```kotlin
plugins {
    kotlin("jvm") version "2.4.20"
    // Opens the classes Spring proxies and the JPA entities, and gives entities the constructor JPA needs.
    kotlin("plugin.spring") version "2.4.20"
    kotlin("plugin.jpa") version "2.4.20"
    id("org.springframework.boot") version "4.2.0"
}

kotlin {
    jvmToolchain(25)
    compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict", "-java-parameters") }
}

// Hibernate makes lazy proxies of entities: their classes and members must be open.
allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

repositories { mavenCentral() }

val eolent = "0.2.0-alpha.19"

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    implementation("com.eolentislabs.eolent:eolent-kernel-web:$eolent")
    implementation("com.eolentislabs.eolent:eolent-kernel-data-postgresql:$eolent") // or eolent-kernel-data-mysql
    implementation("com.eolentislabs.eolent:eolent-tenants:$eolent")
    implementation("com.eolentislabs.eolent:eolent-identity:$eolent")
    implementation("com.eolentislabs.eolent:eolent-audit:$eolent")
    implementation("com.eolentislabs.eolent:eolent-localization:$eolent")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // On MySQL, the driver is the application's choice: no Eolent artifact depends on one.
    // runtimeOnly("com.mysql:mysql-connector-j")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
}

tasks.test { useJUnitPlatform() }
```

`src/main/kotlin/com/example/tickets/TicketsApplication.kt`:

```kotlin
package com.example.tickets

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class TicketsApplication

fun main(args: Array<String>) {
    runApplication<TicketsApplication>(*args)
}
```

`src/main/resources/application.properties`, for development (the application signs its own tokens; section 4 replaces that with an identity provider):

```properties
server.port=${PORT:8081}
spring.threads.virtual.enabled=true
spring.datasource.url=${DB_URL:jdbc:postgresql://localhost:5432/tickets}
spring.datasource.username=${DB_USER:tickets}
spring.datasource.password=${DB_PASSWORD:tickets}
spring.flyway.locations=classpath:db/migration/{vendor}
spring.jpa.open-in-view=false
eolent.list.cursor-key=${EOLENT_CURSOR_KEY}
# Development: tokens signed with this key, whose subject is the principal id.
eolent.jwt.secret=${EOLENT_JWT_SECRET}
eolent.identity.sign-in.principal-id-issuers=urn:eolent:own-token-issuer
# A first tenant and its administrator (development seed).
eolent.tenants.seed[0].id=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
eolent.tenants.seed[0].slug=acme
eolent.tenants.seed[0].name=Acme
eolent.identity.seed[0].tenant-id=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
eolent.identity.seed[0].principal-id=0192f000-0000-7000-8000-00000000000a
eolent.identity.seed[0].email=admin@acme.example
eolent.identity.seed[0].administrator=true
```

To see a token in development, a runner that prints one for the seeded administrator, active only with the profile `dev` (`src/main/kotlin/com/example/tickets/DevTokens.kt`). It prints only while the application signs its own tokens: with an identity provider (section 4) there is no `OwnTokenIssuer`, and it prints nothing.

```kotlin
package com.example.tickets

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.util.UUID

@Configuration
@Profile("dev")
class DevTokens {
    // The application's own key (eolent.jwt.secret) is what makes OwnTokenIssuer exist: with an identity provider
    // instead, there is none, and this prints nothing.
    @Bean
    fun printDevToken(tokens: ObjectProvider<OwnTokenIssuer>) =
        ApplicationRunner {
            val issuer = tokens.ifAvailable ?: return@ApplicationRunner
            val tenant = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
            val admin = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), tenant)
            println("DEV TOKEN admin@acme.example: ${issuer.issue(admin)}")
        }
}
```

Then the wrapper, the database and the first start:

```bash
gradle wrapper --gradle-version 9.9.4
docker run -d --name tickets-db -e POSTGRES_USER=tickets -e POSTGRES_PASSWORD=tickets -e POSTGRES_DB=tickets -p 5432:5432 postgres:18
EOLENT_CURSOR_KEY=$(openssl rand -base64 32) EOLENT_JWT_SECRET="$(openssl rand -base64 48)" ./gradlew bootRun --args='--spring.profiles.active=dev'
```

The application listens on port 8081 (`server.port`), as the reference identity provider of section 4 takes 8080. The host creates the framework's and the platform modules' tables, each module with its own Flyway history, creates the tenant Acme and its administrator, and prints `DEV TOKEN admin@acme.example: ...`. In a second terminal, with that token:

```bash
TOKEN=...   # the printed token
curl -s http://localhost:8081/health/ready
curl -s -H "Authorization: Bearer $TOKEN" http://localhost:8081/api/v1/me/access | jq '{tenantName, permissions}'
```

Every setting is in [the configuration reference](configuration.md).

## 3. A module of your own

A module is a manifest plus the code behind it. Here, a module `notes` with one tenant-scoped entity.

**The manifest**, at `src/main/resources/META-INF/eolent/modules/notes/module.json`, follows the hub's [module schema](https://github.com/eolent/eolent/blob/main/spec/module.schema.json): the module's permissions, entities and operations. The host checks every manifest at startup and refuses to start when one is wrong, when a handler serves an operation no manifest declares, or when a declared operation has no handler.

```json
{
  "manifestVersion": "0.2",
  "name": "notes",
  "version": "1.0.0",
  "displayName": "Notes",
  "permissions": [
    { "name": "Notes.Notes", "displayName": "Notes" },
    { "name": "Notes.Notes.Read", "parent": "Notes.Notes" },
    { "name": "Notes.Notes.Create", "parent": "Notes.Notes" }
  ],
  "entities": [{ "name": "Note" }],
  "operations": [
    { "operationId": "notesNotesCreate", "method": "POST", "path": "/api/v1/notes", "permission": "Notes.Notes.Create", "entity": "Note" },
    { "operationId": "notesNotesGet", "method": "GET", "path": "/api/v1/notes/{noteId}", "permission": "Notes.Notes.Read", "entity": "Note" }
  ]
}
```

The rules of names (module prefix, operation ids, permissions) are the hub's ([module author guide](https://github.com/eolent/eolent/blob/main/docs/module-author-guide.md), sections 1 and 3 onward; its section 2 describes the command line, which `eolent module add` and `entity add` of this stack follow too, see section 2). A new entity takes a path that no other module of the application serves: the two commands read the manifests of your modules and of the installed libraries (which `./gradlew` lists, downloading them if needed) and refuse, before writing anything, a plural whose path is taken, such as `Users` beside the identity module. Give the entity another name or `--plural`. `EOLENT_PATH_CHECK=sources` reads your own modules only, without `./gradlew`. A dry run runs no Gradle either, and says that the installed libraries were not read.

**The table**, in your own migration (`src/main/resources/db/migration/postgresql/V1__note.sql`; a tenant-scoped table has a `tenant_id` that is not null):

```sql
create table note (id uuid primary key, tenant_id uuid not null, title varchar(200) not null);
```

**The entity and the operations** (`Notes.kt`), a create that checks its body and a read by id:

```kotlin
package com.example.tickets

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@Entity
@Table(name = "note")
class NoteRow(
    @Id var id: UUID,
    @Column(nullable = false, length = 200) var title: String,
) : TenantScopedEntity() {
    fun toNote() = Note(id, title)
}

data class Note(val id: UUID, val title: String)

data class CreateNoteBody(@ApiRequired val title: String?)

@RestController
class NotesController(private val unitOfWork: UnitOfWork, private val em: EntityManager, private val ids: IdGenerator) {
    @PostMapping("/api/v1/notes")
    @EolentOperation("notesNotesCreate")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody body: CreateNoteBody): Note {
        val title = body.title?.trim().orEmpty()
        val problem =
            when {
                title.isEmpty() -> PlatformErrors.Items.REQUIRED
                title.length > 200 -> PlatformErrors.Items.TOO_LONG
                else -> null
            }
        if (problem != null) throw ValidationException.of(problem, ProblemLocation.Pointer("/title"))
        return unitOfWork.run { NoteRow(ids.next(), title).also(em::persist).toNote() }
    }

    @GetMapping("/api/v1/notes/{noteId}")
    @EolentOperation("notesNotesGet")
    fun get(@PathVariable noteId: String): Note =
        unitOfWork.run {
            val id = runCatching { UUID.fromString(noteId) }.getOrNull() ?: throw NotFoundException()
            em.find(NoteRow::class.java, id)?.toNote() ?: throw NotFoundException()
        }
}
```

What each part does:

- `TenantScopedEntity`: the row's tenant is set on insert and every query is confined to the caller's tenant; without a tenant, the query fails instead of reading across tenants.
- `UnitOfWork.run { outbox -> ... }`: one transaction, with the events and audit entries of the change in it. `runRetryingConflicts` repeats a change that lost a race; `runSerializable` for rules over several rows.
- `@EolentOperation("<operationId>")`: the request checks (token, tenant, the operation's permission, features) run before the handler. `idempotent = true` takes `Idempotency-Key`; `ifMatch = true` requires `If-Match`.
- A typed body: the OpenAPI description (`/openapi/v1.json`) shows its properties. A Kotlin constructor parameter without a default is required there; `@ApiRequired` marks a nullable one the client must send, so a missing value reaches your validation as null instead of failing the JSON parsing. `@ResponseStatus(HttpStatus.CREATED)` documents the 201 a create answers.
- Errors: throw `ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/title"))` for a `400` (as the create above does), `NotFoundException()` for a `404`, and `ModuleException(ErrorType(ErrorCode.module("Notes", "Notes", "Closed"), 409))` for an error of your module. Such an error is declared in the manifest, beside `operations`: `"errors": [{ "code": "Notes.Notes.Closed", "status": 409, "description": "The note is closed." }]` (a module error is a `409` or a `422`). Every answer is a problem document of the hub's [error format](https://github.com/eolent/eolent/blob/main/spec/error-format.md).
- Audit: inject the `AuditTrail` bean (constructor parameter `audit: AuditTrail`), and in the unit of work call `audit.recordChange(outbox, "notes", "Note", AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown))`, where `shown` is a Jackson `ObjectNode` of what the API shows of the note (for a change, `between(before, after)`). The entry is written with the change; the sample's `Widgets.kt` shows it whole.
- Lists: `@EolentList(sortable = [...], defaultSort = "...")` on a handler that takes a `ListRequest` and returns `ListCursors.page(...)`: the limit, the sort, the filters and the cursor are parsed and checked for you. The sample's [`Widgets.kt`](../samples/conformance-host/src/main/kotlin/com/eolentislabs/eolent/samples/conformance/Widgets.kt) shows a whole list, update with `If-Match` and audit; it reads a tenant's few widgets whole and orders them in memory, where an application reads one page with a keyset condition in SQL.

Roles and users are given through the identity module's API, not in code: `POST /api/v1/roles` (`{"name": ...}`), `POST /api/v1/roles/{id}/grants` (`{"permissions": ["Notes.Notes.Create"]}`) and `POST /api/v1/users` (`{"email": ..., "roleIds": [...]}`), as `/openapi/v1.json` describes. A tenant's administrator holds every permission of the installed modules.

### Lines of a record

An order's lines, an invoice's items: records that are saved, read and deleted only with their record (hub `spec/lines.md`). The record comes first:

```bash
java eolent/Eolent.java entity add Order --module Sales --field title:string:required --delete
java eolent/Eolent.java entity add OrderLine --module Sales --lines-of Order --total total=quantity*unitPrice \
  --field product:string:required --field quantity:int:required --field unitPrice:decimal:required
```

The create and change of an order take `lines`, the whole set in its order; `--total` gives each line an `amount` and the order a `total`, both computed by `OrderTotals`, which is yours to change. `POST /api/v1/orders/actions/preview` computes without saving and `GET /api/v1/order-lines` lists. The lines have no permissions of their own. The command edits the order's own files and refuses, before it writes anything, a file that is no longer as `entity add` wrote it.

## 4. Sign in with an identity provider

The host accepts the access tokens of one OpenID Connect provider. The identity module turns the provider's person into a user of the tenant in the token's `tenant_id` claim: the user already bound to that person, otherwise the invitation of their verified e-mail address. A token without a tenant claim belongs to a host operator. In `application.properties`, instead of `eolent.jwt.secret` and `principal-id-issuers`:

```properties
eolent.jwt.issuer-uri=${EOLENT_IDP_ISSUER}
eolent.jwt.audience=${EOLENT_IDP_AUDIENCE}
eolent.tenants.seed[0].administrator-email=admin@acme.test
eolent.identity.bootstrap.host-operators[0].issuer=${EOLENT_IDP_ISSUER}
eolent.identity.bootstrap.host-operators[0].subject=${EOLENT_HOST_OPERATOR_SUBJECT}
```

The **reference identity provider** is a local ZITADEL with a service that puts `tenant_id` into its tokens, in eolent-dotnet's [`deploy/reference-idp`](https://github.com/eolent/eolent-dotnet/tree/main/deploy/reference-idp) (local use only; its README lists what it needs):

```bash
git clone https://github.com/eolent/eolent-dotnet.git && cd eolent-dotnet/deploy/reference-idp
./up.sh && ./bootstrap.sh
./host-env.sh
```

`host-env.sh` prints the settings with .NET names; they map to the settings above:

| `host-env.sh` | Kotlin setting |
|---|---|
| `Authentication__Authority` | `eolent.jwt.issuer-uri` and the host operator's `issuer` |
| `Authentication__Audience` | `eolent.jwt.audience` |
| `Tenants__Bootstrap__Id`, `__Slug`, `__Name` | `eolent.tenants.seed[0].id`, `slug`, `name` |
| `Tenants__Bootstrap__AdministratorEmail` | `eolent.tenants.seed[0].administrator-email` |
| `Identity__Bootstrap__HostOperators__0__Subject` | `eolent.identity.bootstrap.host-operators[0].subject` |
| `Identity__AutoProvision` | `eolent.identity.sign-in.auto-provision` |

Then, in that folder, `./login.sh admin@acme.test` prints a token of the first tenant's administrator (the first sign-in binds the invitation), and `./login.sh zitadel-admin@eolent-host.localhost` one of the host operator. **A second tenant:** the host operator creates it, and `add-tenant.sh` gives it an organisation and an administrator at the provider:

```bash
OPERATOR=$(./login.sh zitadel-admin@eolent-host.localhost)
ID=$(curl -s -X POST -H "Authorization: Bearer $OPERATOR" -H 'Content-Type: application/json' \
  -d '{"slug":"beta","name":"Beta","administrator":{"email":"admin@beta.test"}}' http://localhost:8081/api/v1/tenants | jq -r .id)
./add-tenant.sh "$ID" Beta admin@beta.test
./login.sh admin@beta.test
```

This repository's CI does the same against its sample ([`check-reference-idp.sh`](../samples/conformance-host/check-reference-idp.sh) with [`reference-idp.properties`](../samples/conformance-host/src/main/resources/reference-idp.properties)) and against an application made by `eolent new`, configured only through the lines of its `deploy/.env.example` ([`tools/cli/check-reference-idp.sh`](../tools/cli/check-reference-idp.sh)); both run the checks of [`tools/reference-idp/check.sh`](../tools/reference-idp/check.sh).

An application that keeps its accounts itself, with no identity provider, uses the same invitations and roles: [its own sign-in](own-sign-in.md).

## 5. What the host exposes

- `GET /health/live` and `GET /health/ready`: no token, no tenant. `ready` answers 503 while the application's database does not answer (a valid connection within the check's time limit) and until the host has finished starting (the seeds and other start-up work have run), and again when it starts to shut down.
- `GET /openapi/v1.json`: every operation of the installed modules. SpringDoc logs at startup that the endpoint is on; it is meant to be: the React kit and the conformance suite read it.
- The operations of the platform modules: tenants (`/api/v1/tenants`), users, roles and access (`/api/v1/users`, `/api/v1/roles`, `/api/v1/me/access`), the host's operators and roles (`/api/v1/host/...`), the audit log (`/api/v1/audit-logs`) and the public interface messages (`/api/v1/localization/resources/{culture}`).

## 6. Testing the application

A test starts the host with `@SpringBootTest` on a real database (Testcontainers' `postgresql` or `mysql` module, or one you start), with an own key and a seed instead of an identity provider, and calls it with tokens from the `OwnTokenIssuer` bean:

```properties
# src/test/resources/application.properties
eolent.jwt.secret=a test key of at least thirty-two bytes for HS256
eolent.identity.sign-in.principal-id-issuers=urn:eolent:own-token-issuer
eolent.tenants.seed[0].id=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
eolent.tenants.seed[0].slug=acme
eolent.tenants.seed[0].name=Acme
eolent.identity.seed[0].tenant-id=6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10
eolent.identity.seed[0].principal-id=0192f000-0000-7000-8000-00000000000a
eolent.identity.seed[0].email=admin@acme.example
eolent.identity.seed[0].administrator=true
```

A seeded user holds what its entry gives: `administrator=true`, or `permissions=Notes.Notes.Create,...`. In a test, `tokens.issue(Caller(PrincipalKind.USER, id, tenantId))` is the bearer token of that user.

## 7. The conformance suite against your host

The hub's [conformance suite](https://github.com/eolent/eolent/tree/main/conformance) is black-box: it runs against any Eolent host, with Node.js 20 or later. Its instructions are in [`spec/conformance/README.md`](https://github.com/eolent/eolent/blob/main/spec/conformance/README.md). It needs a fixtures file that names two tenants, five principals (their tokens come from environment variables) and one tenant-scoped collection of your own that can be created and read by id; the sample's [`conformance-fixtures.json`](../samples/conformance-host/conformance-fixtures.json) is one.

The principal `hostSwitch` is a host operator that may switch into a tenant and read the collection there. A host role holds host permissions only, so this needs `eolent.access.host-principals-may-hold-tenant-permissions=true` and a development host seed that gives it `Tenants.Tenants.Switch` and your collection's read permission (for the notes of section 3, `Notes.Notes.Read` of `notesNotesGet`):

```properties
eolent.access.host-principals-may-hold-tenant-permissions=true
eolent.identity.host-seed[0].principal-id=0192f000-0000-7000-8000-0000000000f1
eolent.identity.host-seed[0].permissions=Tenants.Tenants.Switch,Notes.Notes.Read
```

With an identity provider, the seed names the operator's `issuer` and `subject` too. The simplest test host signs its own tokens, as the sample does (section 6): then every principal is a seed entry, and the tokens come from `OwnTokenIssuer`.

## Where next

- [Configuration reference](configuration.md): every `eolent.*` setting.
- [Stability and upgrades](stability.md): what this alpha promises.
- [AGENTS.md](../AGENTS.md): the layout of this repository, its rules, and how its tests run.
- The [specification](https://github.com/eolent/eolent/tree/main/spec): what every Eolent host does, whatever its language.
