# Changelog

What changed in each release of the `com.eolentislabs.eolent` artifacts, and what an upgrade asks of you. While the
version is `0.x`, a release may break things; every break is listed here ([stability](docs/stability.md)).

## Unreleased

- **Added: tenant seeds** (`TenantSeed`, `ActiveTenants`, `TenantSeeds` in `kernel.tenancy`). A module registers a
  `TenantSeed` bean: the data every tenant starts with, made by an idempotent `ensure()` that runs with the tenant
  set. At every start the seeds run in every tenant (the fixed tenant of a single-tenant deployment, else every active
  tenant the tenants module lists), after the tenants of `eolent.tenants.seed` are created. The tenants module runs
  them for a new tenant from its `tenants.tenant.created` event, with the outbox's retries. A tenant whose seeds fail at
  the start is logged and skipped (the next start tries again). A seed may run twice at once, so it checks and writes
  in one serializable unit of work, or treats a unique violation as already seeded. The start pass runs every seed in
  every tenant in turn, so it grows with the number of tenants; a seed that fails in a new tenant until the outbox
  gives up leaves that tenant to the next start.
- **Changed: JDK 25 no longer has to be your default Java.** The launcher (`eolent/Eolent.java`) starts on any `java`
  from JDK 11 on and, when that is not a JDK 25, runs the command line as a child process on an installed JDK 25 it
  finds: `EOLENT_JAVA_HOME` (when set, nothing else is tried), `JAVA_HOME`, macOS's `java_home` and
  `/Library/Java/JavaVirtualMachines`, Homebrew's keg-only `openjdk@25`, SDKMAN, asdf, IntelliJ's `~/.jdks`, Gradle's
  `~/.gradle/jdks`, `/usr/lib/jvm`, and the usual folders under Program Files. `java eolent/Eolent.java java-home`
  prints the JDK it uses. With none it exits 3 and names an install command that leaves the default Java as it is
  (`brew install openjdk@25` on macOS). The command line gives its JDK to `./gradlew` as `JAVA_HOME`, so
  `migrations apply` and `web sync` work with another Java on the `PATH`. An application's copy of the launcher
  changes only when you copy the new one from an application made by this release.

- **Added: fields of fixed values** (`eolent entity add`, `module add`). `--field status:string:values=Open|InProgress|Closed:default=Open`:
  the server refuses another value with `400 Eolent.Validation` at the field's pointer, a create without the field takes
  the default, each value has a label in the module's `i18n/en.json` and `i18n/cs.json`
  (`<Module>.<Plural>.<Field>.<Value>`), and the generated test uses a valid value and checks both rules. A field of
  values never names the rows: the first required text field without values does.
- **Added: references filter the list, and may be required.** Every reference field is a list filter
  (`filter[ticketId]=<id>`, listed in `x-eolent-filterable`), so a parent's screen can show its children.
  `--field ticketId:guid:required:ref=Ticket` refuses a create without it, or naming no row of the tenant, with `400`;
  the generated test makes the referred rows first, through their use cases. No foreign key: a delete does not look for
  rows that refer to it. A required reference to the entity itself is refused (its first row could not be made).
- **Added: isolation and permission checks in every generated API test.** `eolent new` seeds a second development
  tenant (`second`) with its administrator, and a user of the first tenant with no role (`DevTokens.SECOND_TENANT`,
  `SECOND_ADMINISTRATOR`, `NO_ROLE_USER`). Each entity's API test checks that the other tenant neither reads, lists,
  changes nor deletes a row, and that the user without a role is refused (403). In an application made before, the
  test leaves these checks out and `entity add` says which seeds to add.
- **Changed: entity definitions are `definitionVersion` 2** (`modules/<module>/entities/<Entity>.json`): `values` and
  `default` on a field, and the `plural` of every reference's target. They need `@eolent/web` with definition version 2
  for `--ui`.

## 0.2.0-alpha.6

External sign-in and permissions (hub ADR 0016): the identity module takes roles from the `groups` claim of a token, on
the tenant side and the host side, and can take the ordinary permissions of users and host operators from a company's
permission service. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.6`; the
command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.6` (the `DataGrid` lists and the
`@eolent/ui` contract).

- **Added: roles from the groups of a token** (#63, #65). `eolent.identity.sign-in.group-roles.tenant-roles[<group>]`
  and `.host-roles[<group>]` map a group of the `groups` claim to a role by name, or `@administrator`. Off while empty.
  Only a token newer (`iat`) than the last one applied changes anything; a token without the claim changes nothing, an
  empty array removes. A role given by hand stays; a removal applies to the last administrator too (logged as a
  warning). Changes are audited with a `system` actor. A `groups` claim that is not an array of strings is refused (401).
- **Added: grants from an external source** (#68). With `eolent.identity.external-grants.check-uri` and `.mapping`, the
  ordinary permissions of users and host operators come from the company's permission service, one `GET` per check,
  kept at most 60 seconds; any answer that is not the expected boolean is `503 Eolent.Unavailable`, never a pass. The
  mapping is checked at startup. Administrators and the explicit grants of non-user principals stay the identity
  module's. The operations that change roles, grants or assignments answer `409 Eolent.ExternallyManaged`.
- **Docs:** the getting-started guide has the command line path (`eolent new`) first (#62), and an application guide
  for sign-in in production and the identity provider's gotchas (#64).
- **Conformance:** the sample claims the hub's `groups` and external grants categories (#69).

**Upgrade from `0.2.0-alpha.5`:**
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the
  launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.6`, SHA-256
  `598a67eb010d6a748006e0f486ad5383d289ef19f1dd56abd555e158798f2bc5`, as in the getting-started page).
- **Schema change:** the identity module's migrations V5 and V6 (PostgreSQL and MySQL) add where a role assignment came
  from (`by_hand`, `from_groups`) and the last applied groups of users and host operators. They run at startup, or in
  the deployment kit's `migrate` service; existing assignments become `by_hand`.
- A web project: raise the `@eolent/*` versions in `web/package.json` to `0.2.0-alpha.6`, run `npm install`, then
  `npm run api:generate` for the new `src/generated/sortable.ts`.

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
