# Changelog

What changed in each release of the `com.eolentislabs.eolent` artifacts, and what an upgrade asks of you. While the
version is `0.x`, a release may break things; every break is listed here ([stability](docs/stability.md)).

## 0.2.0-alpha.5

The command line of the Kotlin stack, and the first release on the shared version line: eolent-dotnet and eolent-react
release `0.2.0-alpha.5` too (`@eolent/web` for the first time), so one release of the platform carries one number on
every stack. The platform modules' API and tables do not change.

- **Added: `eolent-cli`**, one self-contained jar on Maven Central, started by the single-file launcher
  `Eolent.java` (`java Eolent.java <command>`, JDK 25), which downloads the jar once and checks the SHA-256 pinned in
  its own source. Every command takes `--json` (one report) and `--dry-run`, and never overwrites a file.
  - `eolent new <Name> [--database postgresql|mysql]`: a Gradle application with the platform modules, development
    settings, a test on a real database, the deployment kit (Dockerfile, compose with a one-shot migration, Caddy,
    backup, restore and a restore drill), `AGENTS.md`, `eolent.json`, `.mcp.json` and the launcher pinned to this version.
    `application-local-idp.properties` runs it against eolent-dotnet's reference identity provider.
  - `eolent module add` and `entity add`: a module in the five layers of hub ADR 0004 with its manifest and guide, and
    entities with typed fields (`--field name:type[:required|:<length>|:precision=P,S|:ref=Entity]`), list (keyset,
    search), create (idempotent), get and change (If-Match), audit entries, the migration for both databases and a test.
    `--delete [--delete-permission <Word>]`, `--no-create` and `--no-update` choose the operations.
  - `eolent migrations add` (an empty pair for a change written by hand) and `migrations apply` (the development database).
  - `eolent web add`, `web sync` and `--ui`: the web project and an entity's screens, through `@eolent/web`
    (Node.js 22.18 or newer).
  - `eolent mcp`: the development-time MCP server over stdio (the official MCP Java SDK), with the 12 tools of the hub's
    contract `spec/tooling/tools.v1.json`: the application's modules, manifests, operations and documents, and the
    commands above; `--allow-database` adds `apply_migrations`.
- **Added (kernel):** `--eolent.openapi.export=<file>` writes the API description without a database, and
  `--eolent.data.migrate-only=true` migrates and exits (the deployment kit's `migrate` service).
- **Changed (kernel):** `eolent.jwt.audience` set but empty next to an identity provider now stops the host at start,
  instead of accepting tokens for any audience; an empty `eolent.jwt.secret` or `eolent.list.cursor-key` counts as unset.
- **Upgrade from `0.1.0-alpha.2`:** change the Eolent version of your build to `0.2.0-alpha.5`. If your settings have an
  empty `eolent.jwt.audience` (for example from an unset environment variable), set it or remove the line. Nothing else
  is required; an application written by hand can keep its files.

## 0.1.0-alpha.2

Fixes from the first agent dry run on `0.1.0-alpha.1`.

- **Fixed:** Hibernate made no lazy proxy of a tenant-scoped entity, because `TenantScopedEntity.tenantId` had a final
  getter (warning HHH000305 at every start). It is open now. Your own entity classes and their members must be open too:
  configure the Kotlin `jpa` and `all-open` plugins as [getting started](docs/getting-started.md) shows.
- **Fixed:** `/health/ready` checked nothing and answered ready with the database down. It now checks every `DataSource`
  of the application and answers 503 while one of them does not answer.
- **Changed:** a seed entry (`eolent.identity.seed`, `eolent.identity.host-seed`) without its required settings stops the
  host with a message that names them, instead of a bare null pointer error.
- **Breaking (Kotlin API):** `IdentityProperties.Seed.tenantId`, `principalId` and `email`, and
  `IdentityProperties.HostSeed.principalId`, are nullable now (they are checked when the settings are bound). Code that
  reads them handles null, or uses `HostSeed.id`. The settings themselves are unchanged.
- **Documentation:** getting started gives a whole new application's files, a module of your own, sign-in with the
  reference identity provider, testing and the conformance suite; [the configuration reference](docs/configuration.md)
  lists every `eolent.*` setting.

## 0.1.0-alpha.1

The first alpha: the kernel and the platform modules (tenants, identity, audit, localization) on Kotlin, Spring Boot 4.2
and JDK 25, on PostgreSQL and MySQL.
