# Changelog

What changed in each release of the `com.eolentislabs.eolent` artifacts, and what an upgrade asks of you. While the
version is `0.x`, a release may break things; every break is listed here ([stability](docs/stability.md)).

## 0.1.0-alpha.2

Fixes from the first agent dry run on `0.1.0-alpha.1`.

- **Fixed:** Hibernate made no lazy proxy of a tenant-scoped entity, because `TenantScopedEntity.tenantId` had a final
  getter (warning HHH000305 at every start). It is open now. Your own entity classes and their members must be open too:
  configure the Kotlin `jpa` and `all-open` plugins as [getting started](docs/getting-started.md) shows.
- **Fixed:** `/health/ready` checked nothing and answered ready with the database down. It now checks the application's
  `DataSource` (the one, or the primary one) and answers 503 while it does not answer.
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
