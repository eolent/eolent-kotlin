# AGENTS.md

Guidance for AI coding agents (and humans) working in this repository.

## What this repository is

The Kotlin and Spring Boot implementation of Eolent. The specification, the conformance suite and the architecture decisions live in the hub, [eolent/eolent](https://github.com/eolent/eolent). When this code and the specification disagree, the specification wins, and the fix is a pull request in one of the two repositories, not a silent difference. [eolent-dotnet](https://github.com/eolent/eolent-dotnet) is the C# implementation: read it for how a problem was solved and for its tests, not for its shapes. This is not a port.

Status: alpha. `0.1.0-alpha.1` is on Maven Central (group `com.eolentislabs.eolent`); the release workflow (.github/workflows/release.yml, docs/releasing.md) stages the 27 artifacts of `kernel/*`, `modules/*/*` and `cli/eolent-cli` and publishes them only from a version tag, with `PUBLISH_ENABLED` on and the `release` environment approved. The user documentation is docs/getting-started.md, docs/configuration.md and docs/stability.md.

## Layout

```
settings.gradle.kts         the projects of the build
gradle.properties           the version of every published artifact (lockstep); every module manifest's version equals it (checkManifestVersions)
gradle/libs.versions.toml   every version that the Spring Boot BOM does not manage; only here
build-logic/                convention plugins: eolent.kotlin-base (toolchain, warnings as errors, ktlint), eolent.kotlin-library (explicit API)
allowed-licenses.json       licences ADR 0005 allows; read by ./gradlew checkLicense
license-ignored-packages.json  the Jakarta EE API jars accepted one by one in hub ADR 0014, by name and version; checkLicense also checks the version
dotnet-ref.txt              the eolent-dotnet commit whose deploy/reference-idp (ZITADEL and its claim target) the reference identity provider job runs
hub-ref.txt                 the hub commit this code is checked against; copies of hub files (the manifest schema, the example manifests) match it, and CI compares them
kernel/eolent-kernel        the kernel: no web and no persistence framework
kernel/eolent-kernel-web    Spring MVC: module discovery, problem details, request checks, API conventions, OpenAPI at /openapi/v1.json (auto-configured); `--eolent.openapi.export=<file>` writes that description without a database and exits (EolentOpenApiExport, with eolent-kernel-data's EolentDataExportSettings; CI compares it with the served one)
kernel/eolent-kernel-data   Hibernate and JDBC: tenant partitioning that fails closed (TenantScopedEntity), UnitOfWork with the outbox in its transaction, the outbox store, writer and dispatch loop, unique violations, the setting store (eolent_setting) and the Settings the modules' settings are read with; its tests are the shared data contracts
kernel/eolent-kernel-data-postgresql, -data-mysql   the kernel's tables per vendor (db/eolent/<vendor>, own Flyway history eolent_schema_history) and Flyway's vendor support; the PostgreSQL one brings the driver, the MySQL one never does
modules/audit/              the audit module: the log written from the audit events (a copy of the hub's audit-entry.schema.json checks each entry), read through auditAuditLogsList and auditAuditLogsGet
modules/identity/           the identity module: a tenant's users (invited, active, disabled), its roles and their grants, role assignments (a caller gives only what it holds; the last administrator who can act stays), each new tenant's administrator role and first administrator, the host's invitation of a tenant administrator, the development seed eolent.identity.seed (refused under a production or prod profile), and sign-in: its TokenClaimsMapping turns an identity provider's token into the user of the tenant the token names (the bound subject, else the invitation of the verified address, else auto-provisioning when eolent.identity.sign-in.auto-provision is on; a disabled user is refused), unless the host brings its own mapping; tokens of eolent.identity.sign-in.principal-id-issuers pass as they are (tests and samples; refused under a production profile); and the host side: the deployment's operators (a token with no tenant claim signs in as the operator registered with its issuer and subject), host roles with host permissions, the built-in host administrator role (every host permission; the deployment keeps an active holder), the bootstrap of the first operators (eolent.identity.bootstrap.host-operators, only while there is none) and the development host seed eolent.identity.host-seed (refused under a production profile); its RoleGrants, tenant and host, is the access check's source unless the host brings its own
modules/localization/       the localization module (eolent-localization-contracts, -application, -api, and the artifact eolent-localization): the public operation localizationResourcesGet and the setting Localization.DefaultCulture, which decides the deployment's and a tenant's default culture where a setting store exists; without the module the default is en
modules/tenants/            the tenants module (hub ADR 0004 layers: eolent-tenants-domain, -contracts, -application, -infrastructure, -api, and the artifact eolent-tenants)
cli/eolent-cli              the command line of the Kotlin stack (`eolent`): ONE self-contained jar (it bundles its dependencies, listed in META-INF/eolent/cli/bundled.txt; its POM lists none), so the launcher checks one pinned hash. Commands so far: help, version, new, module add, entity add, migrations add, migrations apply, web add, web sync; `--json` (one report on stdout), `--dry-run`, exit codes 0/1/2. TemplateEngine renders `{{Name}}` and `{{#Flag}}...{{/Flag}}` templates. `eolent new` writes an application from `src/main/templates/application` (packed with this repository's Gradle wrapper and an index; `.tmpl` files are rendered, others copied), never overwrites a file (a conflict stops it before anything is written; a repeat skips), and writes `eolent/Eolent.java` pinned to the launcher pin it was started with (it refuses to run without one). CI job **generated application (<database>)** generates one per database from the staging repository, adds a module and builds and tests it. `eolent module add <Name> --entity <Entity> [--plural] [--field ...]` writes `src/main/templates/module` into an application (eolent.json names it): the five hub ADR 0004 layers as Gradle projects under modules/<name>/ (wired through the root build's `subprojects` block) and the manifest, then its first entity as `eolent entity add <Entity> --module <Module> [--plural] [--field name:type[:required|:<length>|:precision=P,S|:ref=Entity]]...` writes it from `src/main/templates/entity` (EntityCode writes the field-dependent parts as template values; the first required text field names, sorts and filters; Manifests extends module.json): the entity with list (keyset on the database), create (idempotent), get and change (If-Match), audit entries, the manifest, the migration per vendor with the next free version (Migrations), and a test; EntityOperations: `--delete` (DELETE with If-Match, `--delete-permission <Word>` instead of Delete), `--no-create`, `--no-update` (no endpoint, permission or manifest row; the use cases keep create and update), as template flags Create/Update/Delete/Body/IfMatch; includes and the host dependency go below the anchor lines of settings.gradle.kts and build.gradle.kts. `eolent migrations add <Name>` writes an empty pair `V<n>__<name>.sql` for both vendors (a repeat leaves the existing files as they are) and `eolent migrations apply` runs the application's `./gradlew eolentMigrate` (the host on `--eolent.data.migrate-only=true` with the dev profile). Every `entity add` also writes the entity's definition (modules/<module>/entities/<Entity>.json, the schema of eolent-react's `@eolent/web`: this stack's API path, id parameter and operation ids); its list searches the naming field with `q`. The web project is `@eolent/web`'s, run through npx (Node.js 22.18 or newer; WebTool, its version from libs.versions.toml `eolent-web`, the kit's from `eolent-react`, EOLENT_WEB_PACKAGE replaces it with a packed one): `eolent web add [--auth oidc|own]` writes web/ pointed at port 8081, `eolent web sync` runs `./gradlew eolentOpenApi` and regenerates the typed client, and `--ui` on module add and entity add writes the entity's screens (checked first: no web project or an old Node stops the command before anything is written). CI job **web project (generated application, <oidc|own> sign-in)** packs `@eolent/web` from eolent-react at react-ref.txt and runs a generated web project's type check and tests; with `--auth own` it then runs tools/cli/check-web-browser.sh (the host with the dev profile on PostgreSQL, the Vite server, and the Playwright tests of tools/cli/web-browser, the login answered with the host's DEV TOKEN because a generated host has no login) and, for both sign-ins, the deployment kit check with the web project behind Caddy. CI job **conformance (generated application, <database>)** runs the hub's suite against a generated application with a generated module (tools/cli/check-conformance.sh). The template carries the deployment kit (Dockerfile, deploy/compose.yaml with the database, a one-shot `migrate` service on `--eolent.data.migrate-only=true`, the host and Caddy, deploy/.env.example by Spring names, DEPLOYMENT.md); deploy/backup.sh, restore-drill.sh, restore.sh and lib.sh: a consistent dump with a manifest and a SHA-256, the drill into a scratch database, the restore with migration; CI job **deployment kit (<database>)** runs tools/cli/check-deployment-kit.sh on a generated application (stack, proxy, backup while writing, drill PASS and FAIL, retention, recovery after the volume is deleted); deploy/.env's COMPOSE_PROFILES picks the public service: `api` (Caddy passing /api and /openapi) or `web` (Caddy built from web/Dockerfile serving the web project at / and passing the same), which the check uses when the application has web/
cli/launcher/Eolent.java    the launcher: `java Eolent.java <command>` downloads the pinned eolent-cli from Maven Central (or EOLENT_REPOSITORY / -Deolent.repository), checks the SHA-256 pinned in its own source, caches it in ~/.eolent/cli/<version>/ and runs it in the same JVM; nothing on stdout before the command line runs. The repository copy has `{{Version}}`/`{{Sha256}}` placeholders and starts nothing; the plugin's and an application's copies carry the pin. Held to JDK 11 syntax and APIs (`compileLauncher` compiles it with --release 11) so JDK 11-24 get its "needs JDK 25" message; proxies: https.proxyHost/http.proxyHost/useSystemProxies, else HTTPS_PROXY/HTTP_PROXY
tools/reference-idp         not published: check.sh, the checks of a host against the reference identity provider, sourced by samples/conformance-host/check-reference-idp.sh and tools/cli/check-reference-idp.sh
tools/release               not published: check-publication.py checks the staged Maven publication (release workflow, docs/releasing.md)
tools/platform-openapi      not published: compares the host's /openapi/v1.json with eolent-react's platform.v1.json (pending.txt: operations not built yet)
react-ref.txt               the eolent-react commit whose platform.v1.json the comparison uses and whose browser tests the web sample job runs
samples/conformance-host    not published: the smallest host, in memory, that the hub's conformance suite runs against in CI
```

Planned (K6 of the plan): `kernel/eolent-kernel-testing` and `kernel/eolent-architecture`.

## Platform modules

A module lives in `modules/<module>/` as the layers of hub ADR 0004. Dependencies point inward: `-domain` and `-contracts` use only the kernel; `-application` uses its domain and contracts and the kernel's ports (`UnitOfWork`, never the data layer); `-infrastructure` implements the application's store ports (JDBC on `eolent-kernel-data`, joined to the unit of work's transaction) and ships its tables as plain SQL per vendor at `db/eolent-modules/<module>/{postgresql,mysql}`, migrated with a history of its own (a `ModuleSchema("<module>")` bean); `-api` has the controllers, the auto-configuration and the manifest with its messages at `META-INF/eolent/modules/<module>/`. Another module is used through its `-contracts` only. A use case records the audit entry of each change in its unit of work's outbox (`AuditTrail.recordChange` with `AuditChanges.between(before, after)` of what the API shows, less the version and the time of the change); nothing is recorded while the audit module is not installed. A module's operations must match the React kit's description (CI: `tools/platform-openapi`): Kotlin constructor parameters without a default are required, `@ApiRequired` marks a nullable body property the client must send.

## Modules on the classpath

A module's jar carries its manifest at `META-INF/eolent/modules/<name>/module.json`. The resource files that its `localization.resources` lists are read relative to the manifest, so `i18n/en.json` sits at `META-INF/eolent/modules/<name>/i18n/en.json`. `eolent-kernel-web` finds every module there at startup and checks them as one set.

## Build and test

Needs JDK 25 (the Gradle toolchain asks for it) and Docker for the database tests.

```bash
./gradlew build -x :kernel:eolent-kernel-data:test -x :modules:tenants:eolent-tenants-api:test -x :modules:audit:eolent-audit-api:test -x :modules:identity:eolent-identity-api:test   # compile (warnings are errors), unit tests, ktlint, detekt
./gradlew spotlessApply                              # format
./gradlew :kernel:eolent-kernel-data:test -Peolent.db=mysql:9.7   # the shared data contracts on one database of the matrix: postgres:17, postgres:18, mysql:8.4, mysql:9.7
./gradlew checkLicense                            # ADR 0005 licence check of the published artifacts
```

## The conformance gate

`samples/conformance-host` is a development host: the `widgets` entity of the hub's fixtures in a database (a `TenantScopedEntity` behind `UnitOfWork`, `Idempotency-Key` through the JDBC store), the tenants `alpha` and `beta`, the fixture principals and their grants (the identity module's seeds, eolent.identity.seed for the tenants' users and eolent.identity.host-seed for the host principals; its own tokens, issuer `urn:eolent:own-token-issuer`, pass sign-in as they are), and tokens signed with a public HS256 key (`OwnTokenIssuer`). It runs on PostgreSQL by default; `EOLENT_DB_URL` points it at another database (`EOLENT_DB_USER` and `EOLENT_DB_PASSWORD` are `eolent` by default). With `EOLENT_SAMPLE_TOKENS_FILE=path` it writes each principal's token as a `NAME=token` line. The CI job **conformance (sample, <database>)** starts it on PostgreSQL 18 and on MySQL 9.7 and runs the hub's suite at the commit in `hub-ref.txt` with `EOLENT_REQUIRE_ALL_PRINCIPALS=1` and `samples/conformance-host/conformance-fixtures.json`. It claims `audit`, `concurrency`, `idempotency` and `localization`. Run it locally:

```bash
docker run -d --name eolent-db -e POSTGRES_USER=eolent -e POSTGRES_PASSWORD=eolent -e POSTGRES_DB=eolent -p 5432:5432 postgres:18
./gradlew :samples:conformance-host:bootJar
EOLENT_SAMPLE_TOKENS_FILE=/tmp/tokens.env java -jar samples/conformance-host/build/libs/conformance-host.jar
# on MySQL instead: EOLENT_DB_URL='jdbc:mysql://localhost:3306/eolent?allowPublicKeyRetrieval=true&useSSL=false'
# in a checkout of the hub at hub-ref.txt:
set -a; . /tmp/tokens.env; set +a
EOLENT_BASE_URL=http://localhost:8080 EOLENT_FIXTURES=<this repo>/samples/conformance-host/conformance-fixtures.json EOLENT_REQUIRE_ALL_PRINCIPALS=1 node --test conformance/tests/*.test.mjs
```

The React kit's sample application runs in a real browser against the sample host too (CI job **web sample**): eolent-react at the commit in `react-ref.txt` runs its own end-to-end tests (`pnpm e2e`) with `EOLENT_API_URL` at the sample host and `EOLENT_SAMPLE_TOKENS_FILE` at the tokens it wrote. Locally, with the sample host on port 18080 as above and a checkout of eolent-react:

```bash
EOLENT_API_URL=http://localhost:18080 EOLENT_SAMPLE_TOKENS_FILE=/tmp/tokens.env pnpm e2e   # in eolent-react, after pnpm install
```

The sample also runs against the reference identity provider, ZITADEL from eolent-dotnet's `deploy/reference-idp` at the commit in `dotnet-ref.txt` (CI job **reference identity provider**). `samples/conformance-host/check-reference-idp.sh <path of deploy/reference-idp>` starts it under the `production` profile with `reference-idp.properties` alone (no seed, no own key): the first administrator signs in by the tenants seed's invitation, a second user by an invitation, the provider's host user is the bootstrapped host operator and creates a second tenant, and the two tenants stay apart. The checks are `tools/reference-idp/check.sh`, which each host's script sources after defining how the host starts. CI job **reference identity provider (generated application)** runs the same checks against an application made by `eolent new` (`tools/cli/check-reference-idp.sh <application> <staging repository> <deploy/reference-idp>`): its jar under the `production` profile, migrated first as the kit's `migrate` service does, with only the lines of its `deploy/.env.example` filled in. Locally, after `up.sh` and `bootstrap.sh` in that folder:

```bash
./gradlew :samples:conformance-host:bootJar
samples/conformance-host/check-reference-idp.sh ../eolent-dotnet/deploy/reference-idp
```

The fixtures' switching operator reads a tenant's widgets once it acts within the tenant, so its host-level role names `Widgets.Widgets.Read`. That counts only with `eolent.access.host-principals-may-hold-tenant-permissions=true` (off by default; the sample turns it on), and only within the resolved tenant; a grant stored for a tenant never reaches a host principal.

## Rules

- Kotlin first. Library projects use explicit API mode: every public declaration is deliberate.
- Constructor injection only; no field injection, no `lateinit` in production code; configuration through `@ConfigurationProperties` data classes.
- Spring MVC on virtual threads. No coroutines in a public API. No `RestTemplate`; use `RestClient` and, in tests, `RestTestClient`.
- PostgreSQL and MySQL are both tier 1: every data change is tested on both, with real databases in Testcontainers. No H2.
- Tenancy: a tenant-scoped entity extends `TenantScopedEntity`. Hibernate's `@TenantId` confines only the SQL Hibernate generates; native SQL and JDBC add the tenant condition themselves. The tenant Hibernate binds is never null (it writes `tenant_id = coalesce(?, tenant_id)`): with no tenant it gets a value that `TenantIdType` refuses to bind, so the statement fails with `TenantRequiredException`. Hibernate takes the tenant when the session opens, so a transaction runs in the tenant of the scope that began it.
- On MySQL, UUIDs are `BINARY(16)`, instants are `DATETIME(6)` in UTC, and framework tables use `utf8mb4_0900_bin`.
- Changes and their events commit through `UnitOfWork` (`run`, `runSerializable`, `runRetryingConflicts`), which begins its own transaction and types the failures: `ConcurrencyConflictException` (412), `UniqueViolationException`, `TenantRequiredException`. Plain JDBC binds UUIDs and instants through `SqlVendor`.
- A new dependency: check its licence against hub ADR 0005, put its version in `gradle/libs.versions.toml` (unless the Spring Boot BOM manages it), and add a row to the ADR's table in the hub. A MySQL JDBC driver is never a dependency of a published artifact (test scope or the application's own choice only).
- Every commit is signed off (`git commit -s`); see [CONTRIBUTING.md](CONTRIBUTING.md).
- This is a public repository: only public project material goes in. Plans and decisions live outside it.
