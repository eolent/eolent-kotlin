# Plan: the Parties add-on module for Kotlin (eolent-parties-kotlin)

Status: proposed 2026-12-09. The Kotlin implementation of the Parties add-on of Eolent (hub PRD `docs/prd/parties.md`, ERD `docs/erd/parties.md`, ADR 0013 and `docs/plans/add-on-modules.md`), in its own repository `eolent/eolent-parties-kotlin`, next to `eolent/eolent-parties-dotnet` and `eolent/eolent-parties-react`. David chose to build it now so that the party-checks add-on (integrations plan step I7, `INTEGRATIONS-PLAN.md` section 9.2) can have a Kotlin part.

## Why

A Kotlin application cannot use Parties today: [stability.md](../stability.md) says the add-ons have no Kotlin implementation. The React kit is generated from the .NET module's OpenAPI description, so a Kotlin host that serves the same description gets the Parties screens for free.

## Decisions

| # | Decision |
|---|---|
| 1 | The module is its own repository, with its own version and release, built on the **released** `eolent-kernel*` and `eolent-tenants`/`eolent-identity` artifacts of Maven Central (the latest `0.2.0-alpha`, `0.2.0-alpha.6` today). It has no source dependency on this repository. A nightly workflow builds it against the kernel's `main` (a composite build of a checkout of this repository). |
| 2 | The same manifest as .NET: the same permissions, entities, operations (`operationId`, method, path), events and message keys. The manifest `version` equals the packages' version. A test compares the Kotlin manifest with the .NET one (`dotnet-ref.txt` names the commit; a CI job checks the copies against `eolent-parties-dotnet`, as `hub-ref.txt` does here). |
| 3 | The same layers as every Kotlin module of this repository: `domain`, `contracts`, `application`, `infrastructure`, `api`, and the artifact `eolent-parties`. Group `com.eolentislabs.eolent`, artifacts `eolent-parties-*`, package `com.eolentislabs.eolent.parties`. ArchUnit-free architecture tests read the Gradle graph and the bytecode imports (no domain or application import of Spring, JPA, JDBC or the web layer; contracts import nothing of the module). |
| 4 | Data: JPA entities on `TenantScopedEntity` (Hibernate confines every statement to the tenant), tables with the module's own Flyway history (`ModuleSchema("parties")`, `db/eolent-modules/parties/{postgresql,mysql}`), the same table and index design as the ERD (composite keys that carry the tenant, one-primary-address marker, unique numbers per country, unique e-mail, the check on the membership period). Both databases are tested, PostgreSQL 18 and MySQL 9.7, with a shared data contract like the kernel's. |
| 5 | The rules (validation, normalisation, namesakes and distinct pairs, overlaps, hierarchy, erasure, legacy identifiers and tombstones) are ported use case by use case, with the tests of the .NET module ported next to them; each test of a PRD requirement says so (`@Requirement("C1")`) and a CI job runs the hub's `scripts/requirements-check.mjs`. |
| 6 | OpenAPI: the Kotlin host serves its description with springdoc and the kernel's profile (`x-eolent-*`, problem answers). The golden file is the .NET one, `openapi/parties.v1.json`, copied to `src/test/resources` at the commit of `dotnet-ref.txt`. The test compares **the contract**, after resolving `$ref`s: every path and method, `operationId`, tag, `x-eolent-permission`/`tenancy`, parameters (name, place, required), request bodies (media types, property names, which are nullable and required) and the response statuses with the property names of the success body. Differences that no client can see (schema component names, descriptions, ordering of keys, `examples`) are not compared. A difference is fixed in the module, or, when the cause is the kernel's generation, in a kernel PR here, never in the test. |
| 7 | Not published here: the Maven Central namespace, signing key and portal token are David's to set up. The release workflow is modelled on this repository's (`release.yml`) and refuses to run without them; it is dry-run only until then. |

## Known gaps in the kernel (not fixed here)

- `ValidationItem` has no named arguments, so `existingId` of the duplicate answers (`Parties.Person.EmailExists`, ...) is not in the message text and not in the response; the code, the pointer and the translated detail are. The .NET module's items carry it. The kernel takes item arguments from the release after `0.2.0-alpha.19` (`ValidationItem.arguments`); the module passes the id from then on.
- The tombstone key (`Parties:TombstoneSecret` in .NET) becomes the property `eolent.parties.tombstone-secret`, required (at least 16 characters) only when a record with a legacy identifier is erased, as in .NET.

## What the party-checks add-on needs from Parties (recorded here, not built)

Lookup by id and in bulk (`CompanyLookup`, `PersonLookup`: found in `contracts`), the registration and tax numbers normalised the way Parties stores them, and the events `parties.company.created|updated|erased` and `parties.person.*` with the id in `data`, delivered through the outbox (the add-on subscribes after the commit and reads the current state through the lookup).

## Order of work (each a pull request of eolent/eolent-parties-kotlin unless stated)

| PR | Content | Done when |
|---|---|---|
| 0 | This plan (eolent-kotlin) | ReviewBot green, merged |
| 1 | Repository skeleton: Gradle build and build-logic (explicit API, ktlint, detekt, warnings as errors), licence files, `AGENTS.md`, `.reviewbot.yaml`, Dependabot, DCO, CI skeleton, the architecture tests | build green with no module code |
| 2 | Domain, contracts, application: rules and use cases with the stores as ports, tested with in-memory stores | unit tests green |
| 3 | Infrastructure: entities, stores, migrations for PostgreSQL and MySQL, the data contract | data jobs green on both databases |
| 4 | API: manifest, controllers, messages (en, cs), auto-configuration, HTTP tests, the OpenAPI comparison | HTTP tests and the comparison green |
| 5 | Nightly against the kernel's `main`, release workflow (no publication), `docs/releasing.md`, README | workflows lint and a manual dry run |
| 6 | eolent-kotlin: `docs/stability.md` says the Parties add-on exists; the hub's `modules/catalog.json` gets the Kotlin entry if the schema fits | merged |

## Done

`main` of eolent-parties-kotlin builds with tests green on PostgreSQL and MySQL, its OpenAPI contract equals the .NET module's, and this plan and the stability change are merged. The release (version, tag, Maven Central) is David's.
