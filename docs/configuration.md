# Configuration reference

Every setting of the Eolent artifacts, under `eolent.*`, as Spring Boot reads them (`application.properties`, environment variables such as `EOLENT_JWT_ISSUER_URI`, command line). A setting that is not set has the default shown. Durations take Spring's forms (`30s`, `1h`, `PT1H`).

Settings marked **development** are for development, tests and samples: a host started with the profile `production` or `prod` refuses to start with them.

## Tokens: `eolent.jwt.*`

The host verifies bearer tokens with one key source. With none set, every token is refused. An empty value counts as unset, for these and for `eolent.list.cursor-key`, except `eolent.jwt.audience`: set but empty next to `issuer-uri` or `jwk-set-uri`, it stops the start, so a forgotten audience never accepts tokens issued for another application. An application that signs its users in itself sets `secret` and `audience`: [its own sign-in](own-sign-in.md).

| Setting | Default | What |
|---|---|---|
| `eolent.jwt.issuer-uri` | none | the identity provider's issuer; its keys come from its discovery document, and a token's `iss` must equal it |
| `eolent.jwt.jwk-set-uri` | none | the provider's key set, instead of `issuer-uri` (the issuer is then not checked) |
| `eolent.jwt.secret` | none | a shared HS256 key of at least 32 bytes, for tokens the application signs itself (`OwnTokenIssuer`); never together with the two above |
| `eolent.jwt.audience` | none | when set, a token must name it in `aud` (`OwnTokenIssuer` writes it). Recommended with a provider that issues tokens for other applications too |

## Tenancy: `eolent.tenancy.*`

| Setting | Default | What |
|---|---|---|
| `eolent.tenancy.base-domain` | none | `<slug>.<base-domain>` selects a tenant by the request's host name; unset turns this off |
| `eolent.tenancy.reserved-labels` | empty | labels of the host name that never select a tenant, for example `api,www` |
| `eolent.tenancy.mode` | `multi` | `single` (one built-in tenant, no tenant resolution, no host principals) or `multi` ([hub ADR 0017](https://github.com/eolent/eolent/blob/main/docs/adr/0017-single-and-multi-tenant-deployments.md)) |
| `eolent.bound-tenants.<module>` | built-in tenant in `single` | The id of the tenant that owns the rows of the module's `boundTenant` entities ([bound-tenant entities](#bound-tenant-entities)); required in `multi` for a module that has them |
| `eolent.tenancy.built-in-tenant-id` | none | `single` only, required: the built-in tenant's id, not the nil UUID |
| `eolent.tenancy.built-in-tenant-name` | none | `single` only: the built-in tenant's display name |

A `single` deployment refuses to start with `base-domain`, `reserved-labels`, the tenants module or
`eolent.access.host-principals-may-hold-tenant-permissions`. It ignores `X-Eolent-Tenant`, treats a token without
`tenant_id` as the built-in tenant's, refuses a token naming another tenant, and does not offer host-only operations
(404, left out of the OpenAPI description). The identity module runs without the tenants module. In `single` it has no host operators: it refuses
`eolent.identity.bootstrap.host-operators`, `eolent.identity.host-seed` and `eolent.identity.sign-in.group-roles.host-roles`,
a token with no tenant claim is a user of the built-in tenant, and the first administrators are the addresses of
`eolent.identity.bootstrap.tenant-administrators`. `eolent new` makes a `single` application unless it is given
`--tenancy multi`.

`eolent.tenancy.fixed-tenant-id` was removed: a deployment that still sets it stops at start-up with an error. A deployment with
one tenant sets `eolent.tenancy.mode=single` and `eolent.tenancy.built-in-tenant-id`; one with several tenants sets `multi` and
no fixed tenant.

## Permissions: `eolent.access.*`

| Setting | Default | What |
|---|---|---|
| `eolent.access.host-principals-may-hold-tenant-permissions` | `false` | lets host roles name tenant permissions, which count while the host operator acts within a tenant (for operators that read a tenant's data, and the conformance suite's `hostSwitch`); a grant of a tenant never reaches a host operator |

## Lists: `eolent.list.*`

| Setting | Default | What |
|---|---|---|
| `eolent.list.cursor-key` | a new random key at each start | the AES-256 key of list cursors, 32 bytes in Base64, the same on every instance (`openssl rand -base64 32`). Unset, cursors end with a restart and do not work across instances, and the host logs a warning |
| `eolent.list.cursor-lifetime` | `1h` | how long a cursor is valid |

## Operations over several records: `eolent.bulk.*`

| Setting | Default | What |
|---|---|---|
| `eolent.bulk.max-records` | `200` (1 to 1000) | the most records of one `delete-many`, `change-many` or `restore-many` request (hub `spec/many-rows.md`); outside the range the host does not start |

## Events: `eolent.events.*`

| Setting | Default | What |
|---|---|---|
| `eolent.events.schema-base-uri` | none | resolves a relative `dataSchema` of a manifest event; ends with `/` |

## The API description without a database: `eolent.openapi.export`

`--eolent.openapi.export=<file>` starts the host on a free port without touching a database, writes the description it serves at `/openapi/v1.json` to the file (without `servers`) and exits with 0, before any seed or bootstrap runs; exit 1 when it could not. While exporting, Flyway, the framework's and the modules' migrations and the outbox loop are off, Hibernate reads no JDBC metadata, and the database (`postgresql` or `mysql`) and Hibernate's dialect come from `spring.datasource.url`, which must name one; the application's own settings for these are overridden for that run only. The export always takes a free port (it overrides `server.port`, also one given on the command line), so it runs next to a host that is up. The context is built as usual: a bean of the application's own that connects to a database or another service while it is created makes the export fail; open such connections lazily. An application made with `eolent new` has the Gradle task `eolentOpenApi` (`build/openapi/v1.json`).

## Data: `eolent.data.*`

| Setting | Default | What |
|---|---|---|
| `eolent.data.migrate` | `true` | migrate the framework's own tables (`eolent_outbox`, `eolent_idempotency`, `eolent_sequence`, `eolent_setting`) at startup, with their own Flyway history; with `false` the start fails when the table of load marks (`eolent_load_mark`) is missing; other tables are not checked |
| `eolent.data.outbox.dispatch` | `true` | run the loop that delivers committed events in this process |
| `eolent.data.outbox.poll-interval` | `1s` | how long the loop waits for a commit before it looks for due events anyway |
| `eolent.data.outbox.prune-interval` | `1h` | how often delivered events past their retention are removed |
| `eolent.data.migrate-only` | `false` | start, migrate (the application's Flyway migrations, then the framework's and the modules' tables) and exit with 0 before any seed, bootstrap or request; the web server takes a free port, and the outbox loop and the job scheduler are off. The one-shot migration step of a deployment, before the host (which then runs with `spring.flyway.enabled=false` and `eolent.data.migrate=false`) |
| `eolent.data.vendor` | — | `postgresql` or `mysql` when the database must not be asked; unset, the data layer reads it from a connection (the export below sets it from `spring.datasource.url`) |

Each platform module migrates its own tables at startup, with a Flyway history of its own (`eolent_<module>_schema_history`).

## Secret settings: `eolent.secrets.*`

The key ring of secret settings, [secrets of records](secrets.md) and webhook signing secrets (hub ADRs 0020 and 0026): AES-256-GCM, the key id stored with each value. Keep the keys apart from the database and back them up whenever the database is backed up: a value whose key is lost cannot be read. A host whose modules declare a secret setting or a secret column does not start under a `production` or `prod` profile without a key ring.

| Property | Default | Meaning |
|---|---|---|
| `eolent.secrets.keys-path` | none | a folder of key files `<id>.key`, each 32 random bytes in Base64 (`openssl rand -base64 32`) |
| `eolent.secrets.current-key` | none | the id of the key new values are written with; older keys stay readable |
| `eolent.secrets.inline-keys.<id>` | none | a key given inline instead of a folder, for development and tests; a `production` or `prod` profile refuses to start with one (keys belong in `eolent.secrets.keys-path`) |

To rotate: add a new key file, make it the current key, restart every instance, and let the re-encryption jobs (`Settings.Secrets.Reencrypt`, `Settings.HostSecrets.Reencrypt`, daily) write the old values again; remove the old key only after their runs report that no value uses it.

## Jobs: `eolent.jobs.*`

With the jobs module installed (hub ADR 0019, `spec/jobs.md`).

| Property | Default | Meaning |
|---|---|---|
| `eolent.jobs.enabled` | `true` | run the scheduler on this instance; `false` keeps the operations (a web-only instance) |
| `eolent.jobs.poll-interval` | `15s` | how often the scheduler looks for due occurrences, due attempts and stopped instances' attempts |
| `eolent.jobs.run-retention` | `30d` | ended runs older than this are removed by the host job `Jobs.Runs.Prune` |
| `eolent.jobs.max-concurrent-attempts` | `16` | attempts this instance runs at the same time |
| `eolent.jobs.max-concurrent-entries` | `16` | entries of queued jobs this instance works on at the same time, a share of its own beside the attempts above |
| `eolent.jobs.instance-name` | a random name | names this instance in the runs it owns (the `owner` of a running attempt) |

## Outgoing calls: `eolent.outgoing-addresses.*`

With `eolent-kernel-http` (`docs/integrations.md`): the check of outgoing addresses that a tenant or an operator can set.

| Property | Default | Meaning |
|---|---|---|
| `eolent.outgoing-addresses.exempt` | none | `host:port` pairs let through the check, for a test deployment (the conformance suite's webhook receiver); a `production` or `prod` profile refuses to start with one |
| `eolent.outgoing-addresses.require-https` | `true` | `false` allows `http` targets, for development and tests only; refused under a production profile |
| `eolent.outgoing-addresses.clients.<name>.allowed-networks` | none | private networks (CIDR) that the client `<name>` may reach although it checks addresses (hub ADR 0025); the host does not start with an entry or a name that is not allowed (`docs/integrations.md`, "A system on a private network") |

## Mail: `eolent.mail.*`

With `eolent-mail` (`docs/mail.md`): the delivery of the e-mail that modules queue. The relay and the sender are settings (`Mail.Smtp.*`, `Mail.Sender.*`), not properties.

| Property | Default | Meaning |
|---|---|---|
| `eolent.mail.deliver` | `true` | `false` keeps the queue and the settings and sends nothing from this instance |
| `eolent.mail.poll-interval` | `PT1S` | how often the dispatcher looks for due messages |
| `eolent.mail.send-timeout` | `PT30S` | the limit of one attempt (connect, STARTTLS, login, send) |
| `eolent.mail.retry-delay`, `max-retry-delay` | `PT30S`, `PT1H` | the wait after the first failed attempt (it doubles) and the longest wait |
| `eolent.mail.max-attempts` | `10` | a message whose attempts failed this many times ends as failed |
| `eolent.mail.max-concurrent-sends` | `4` | messages sent at once on this instance |
| `eolent.mail.retention` | `P30D` | how long an ended message (and so its key) is kept; at least 7 days |
| `eolent.mail.trusted-authorities` | none | a PEM file of the authorities of a relay on a private network, trusted in addition to the Java runtime's |
| `eolent.mail.check-certificate-revocation` | `true` | whether the relay's certificate is checked for revocation; the check gives way only when no revocation information can be had (an authority of your own that publishes none) |

The relay is an outgoing client named `mail`: a relay on a private network is reached only when `eolent.outgoing-addresses.clients.mail.allowed-networks` lists it.

## Tenants: `eolent.tenants.*`

| Setting | Default | What |
|---|---|---|
| `eolent.tenants.seed[n].id`, `.slug`, `.name` | none | tenants the deployment must have, created at startup when missing |
| `eolent.tenants.seed[n].administrator-email` | none | the address of that tenant's first administrator: the identity module invites it, and the first sign-in with that verified address binds the invitation |
| `eolent.tenants.directory-cache-duration` | `10s` | how long an instance remembers a tenant it resolved; another instance serves a suspended tenant's users for up to this long |
| `eolent.tenants.slug-reuse-cooldown` | the directory cache plus 30 seconds, at least a minute | how long a slug that a rename gave up stays taken, so no instance still maps it to the old tenant |
| `eolent.tenants.pending-administrator-lifetime` | `24h` | how long the address of a new tenant's first administrator waits for the identity module |

## Identity: `eolent.identity.*`

| Setting | Default | What |
|---|---|---|
| `eolent.identity.sign-in.auto-provision` | `false` | a person who signs in with no invitation gets a user with no role; off, only invited people sign in |
| `eolent.identity.sign-in.auto-provision-limit-per-minute` | `60` | the most users auto-provisioning creates per tenant per minute, per instance; over it the sign-in answers 429 |
| `eolent.identity.sign-in.principal-cache-duration` | `30s` (0 to 60) | how long an instance remembers which user a token belongs to; another instance refuses a disabled user within this time |
| `eolent.identity.sign-in.last-seen-interval` | `1h` | how rarely a user's last sign-in is written |
| `eolent.identity.sign-in.former-issuer.issuer` | none (off) | a deployment that changes its identity provider names the exact `iss` its people are bound to now (hub ADR 0037, `spec/tokens.md` section 5b). A user of the tenant moves to the token's issuer and subject at their own first sign-in when the pair is new, the address is verified and is theirs, they are active and bound to exactly this issuer, the time is before `until`, and a tenant administrator is listed in `administrators`. The id, roles and name stay; the move is audited and publishes `identity.user.moved`. Set together with `until`, or the host does not start; so it does not with `until` more than 90 days ahead, with this equal to `eolent.jwt.issuer-uri`, or with a key set (`eolent.jwt.jwk-set-uri`) and no `issuer-uri` |
| `eolent.identity.sign-in.former-issuer.until` | none | a UTC time (`2027-01-31T00:00:00Z`), at most 90 days ahead; the rule is off from then (the host starts with a warning that the setting can go) |
| `eolent.identity.sign-in.former-issuer.administrators[n]` | none | the addresses of the tenant administrators who may move (compared the way an invitation compares addresses: trimmed and in lower case, otherwise exactly); an empty list starts with a warning, as no administrator is moved then. People the rule cannot move are reset one at a time: `POST /api/v1/users/{userId}/actions/reset-sign-in` (permission `Identity.Users.ResetSignIn`); `GET /api/v1/users?filter[awaitingMove]=true` lists who is still bound to the former issuer |
| `eolent.identity.sign-in.claims.*` | `iss`, `sub`, `tenant_id`, `email`, `email_verified`, `name`, `groups` | the names of the provider's claims (`issuer`, `subject`, `tenant`, `email`, `email-verified`, `name`, `groups`) |
| `eolent.identity.sign-in.group-roles.tenant-roles[<group>]` | none (off) | assignments from groups (hub spec/permissions.md section 2): the tenant role a group of the token's groups claim gives, by name, or `@administrator` for the tenant's administrator role. Every person the company puts in a group mapped to `@administrator` becomes an administrator without anyone in the application granting it. A token whose groups claim no longer has the group takes the role, also from the tenant's last administrator (logged as a warning; a host operator invites a new one); a token without the claim changes nothing; an older token than the last one reconciled changes nothing; a role given by hand stays. A mapped role the tenant does not have is skipped |
| `eolent.identity.sign-in.group-roles.host-roles[<group>]` | none (off) | host roles from groups: the host role a group gives a host operator's token (no tenant claim), by name, or `@administrator` for the host administrator role; a tenant user's token never gives a host role. The same rules as the tenant roles: newest token wins, a token without the claim changes nothing, a role given by hand stays, a removal applies to the last host administrator too (logged) |
| `eolent.identity.sign-in.group-roles.max-token-lifetime` | `60s` (1 to 60) | while group roles are on, a token with a groups claim needs an `iat` and may live at most this long, or it is refused (401) |
| `eolent.identity.external-grants.check-uri` | none (off) | grants from the company's permission service (hub ADR 0016): one `GET` per mapping row and principal, `{issuer}`, `{subject}`, `{tenant}`, `{resource}`, `{verb}` filled in; the users' and operators' ordinary permissions come from it, administrators stay the identity module's, agents keep their explicit grants. While on, the identity operations that change roles, grants or role assignments, and an invitation that names roles, answer `409 Eolent.ExternallyManaged`; the host's invitation of a tenant administrator stays. A service that cannot answer (any non-2xx, a timeout, no boolean) gives `503`, never a pass |
| `eolent.identity.external-grants.allowed-pointer` | `/allowed` | the JSON Pointer of the boolean in the service's answer |
| `eolent.identity.external-grants.mapping[n].resource`, `.verb`, `.grants`, `.scope` | none | what passing `verb` on `resource` grants (permission names an installed module declares), `tenant` (default) or `host`; checked at startup |
| `eolent.identity.external-grants.cache-duration` | `30s` (0 to 60) | how long an answer for a principal is kept |
| `eolent.identity.external-grants.timeout` | `2s` | the connect and read timeout of each check |
| `eolent.identity.sign-in.principal-id-issuers` | none | **development**: issuers whose tokens carry the principal id as `sub` and pass as they are (`urn:eolent:own-token-issuer` for `OwnTokenIssuer`) |
| `eolent.identity.bootstrap.host-operators[n].issuer`, `.subject`, `.display-name` | none | the first host operators of a new installation, by the issuer and subject of their tokens; created with the host administrator role only while there is no host operator |
| `eolent.identity.bootstrap.tenant-administrators[n]` | none | `single` only: the e-mail addresses of the first administrators, invited at startup to the administrator role. An address is invited once: one that already has an invitation or a user is left as it is, so a demoted or disabled administrator stays so |
| `eolent.identity.seed[n].tenant-id`, `.principal-id`, `.email` | none | **development**: users created at startup, active, with these ids; `principal-id` and `email` are required, `tenant-id` is required in `multi`, and in `single` it is the built-in tenant's or left out |
| `eolent.identity.seed[n].administrator`, `.permissions` | `false`, empty | the seeded user is the tenant's administrator, or holds these permissions through a role `seed:<principal-id>` |
| `eolent.identity.seed[n].disabled` | `false` | the seeded user is created disabled (a test of a disabled caller; a user that exists already keeps its status) |
| `eolent.identity.host-seed[n].principal-id` (required) | none | **development**: host operators created at startup, with this id |
| `eolent.identity.host-seed[n].issuer`, `.subject` | `urn:eolent:own-token-issuer`, the principal id | the issuer and subject the operator's tokens carry; set both for an operator of an identity provider |
| `eolent.identity.host-seed[n].display-name`, `.administrator`, `.permissions` | none, `false`, empty | the seeded operator is the host administrator, or holds these permissions (tenant permissions count only with `eolent.access.host-principals-may-hold-tenant-permissions`) |

A seed entry without its required settings stops the host at startup with a message that names them.

### Why a sign-in was refused

A refused sign-in answers every caller the same way, `401 Eolent.Unauthenticated`, so nobody learns from the answer whether an address is known. The reason is in the log of the host instead: the logger `com.eolentislabs.eolent.identity.application.SignInResolver` writes one line at info level for each refused request (a person who is refused and tries again writes a line every time, so a user who is disabled and a program that keeps calling write many; filter on the text). There is no setting for it, and the line has no address, subject, name or token:

```
Sign-in refused: reason=<code> issuer=<the token's iss> tenant=<tenant id> user=<user id, or - when no user is concerned>
```

| `reason` | What it says | What to do |
|---|---|---|
| `no-user` | no user is bound to the token's issuer and subject, there is no invitation for its address and auto-provisioning is off | invite the person, or turn on `auto-provision` |
| `address-not-verified` | the token has no address, or its issuer did not mark it as verified (`email_verified`), so no invitation can be found | make the provider send a verified address |
| `user-disabled` | the user (named by `user`) is disabled | enable the user |
| `other-issuer` | the address is the user's (`user`), who is bound to another issuer than the token's, and no former-issuer rule applies | change of issuer: see `former-issuer`; or reset the user's sign-in |
| `address-taken` | the address belongs to another user (`user`) of the same issuer, who is bound to another subject than the token's (a holder of another issuer is `other-issuer` or a former-issuer reason instead); with auto-provisioning on, the reason also covers a holder that a parallel request created while this one was being provisioned, whatever its issuer | find out which account the person uses; reset the one that is wrong |
| `former-issuer-until-passed` | the user (`user`) is bound to the former issuer and the end date of the rule has passed | reset the user's sign-in |
| `former-issuer-not-bound` | the rule is on, and the user (`user`) who has the address is not bound to exactly the former issuer (to a third issuer, say) | check the former issuer's setting against the user's issuer (`awaitingMove`); reset the user's sign-in |
| `former-issuer-administrator-not-listed` | the rule is on, the user (`user`) is bound to the former issuer and is a tenant administrator whose address is not in `former-issuer.administrators` | list the address, or reset the user's sign-in |
| `former-issuer-user-not-active` | the rule is on, the user (`user`) is bound to the former issuer and is disabled | enable the user |
| `subject-unusable` | the token's issuer or subject is empty or longer than the columns (500 and 200 characters) | none; the provider's token is wrong |

What the log cannot tell apart: whether the token had no address or an unverified one (`address-not-verified` for both); that the address of a token is not the user's (the user is found by the address, so it is always the user's); and a refusal answered from the principal cache (a disabled user within `principal-cache-duration`, which writes no line again, as the database is not read) and a token whose tenant does not exist or is malformed (refused before the sign-in, no line). A sign-in that is answered `429 Eolent.RateLimited` (auto-provisioning over its limit) is no refusal and writes no line.

## Localization

The localization module declares the setting `Localization.DefaultCulture` (default `en`, a tenant may override it). Its values are stored in the application's database (table `eolent_setting`); there is no API to change them yet.

## Bound-tenant entities

A manifest entity with `"tenancy": "boundTenant"` ([hub tenancy contract](https://github.com/eolent/eolent/blob/main/spec/tenancy.md), section 4) has no tenant column: all its rows belong to one tenant, which the deployment names with `eolent.bound-tenants.<module>`. Its operations are `tenantScoped`. An application that has such an entity and no bound tenant for its module does not start; a `BoundTenantProvider` bean of the application's own replaces the setting.

```kotlin
@Entity
@Table(name = "products")
@BoundTenant("shop")
@Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
open class Product(
    @field:Id open var id: UUID = UUID(0, 0),
) : BoundTenantEntity()
```

The further tables of such a record are `BoundTenantEntity` classes too. In any other tenant the rows do not exist (empty lists, `404`), a write is `403`, and the permission of a `POST` on the entity's collection passes no check, the tenant administrator's included; `GET /api/v1/me/access` leaves it out there. That permission cannot be used by an operation of another kind of entity. Code that runs without a tenant (a host job, an import of the application's own) is refused as well: run it in the bound tenant, `TenantContext.inTenant(bound) { ... }`, or declare the job `boundTenant`. Native SQL and plain JDBC are outside these checks.

## Tables of another application

An imported entity ([hub ADR 0018](https://github.com/eolent/eolent/blob/main/docs/adr/0018-imported-entities.md)) is a `BoundTenantEntity` over a table that the other application keeps writing. No migration covers it.

- The table's own key is the `@Id`. The API identifier is a second attribute, `@ImportedIdentifier` on a column with `insertable = false, updatable = false` and `@Generated(event = [EventType.INSERT])`: the database gives it and nothing writes it.
- A date or a time without a zone that the other application wrote needs `@JdbcType(LocalDateJdbcType::class)` or `@JdbcType(LocalDateTimeJdbcType::class)` of Hibernate. Without it Hibernate converts through the JDBC time zone (UTC in Eolent) and the zone of the JVM, and the value moves; the generated row classes have it.
- The version is one the database keeps: `xmin` on PostgreSQL, a column that changes with every update on MySQL, mapped the same way with `event = [EventType.INSERT, EventType.UPDATE]`. `RowVersions.combine` makes one version of the record from the versions of all its rows.
- A change locks the rows first (`ImportedRows.lock`, the root before the parts), compares the version of the rows the lock returns, then writes, all in one transaction.
- A rule of the other application's database that refuses such a write (a check, a foreign key, a trigger) answers `409 Eolent.RefusedByDatabase`, with nothing written. The database's message holds values, so it is neither answered nor logged: the log has the SQLSTATE, and on PostgreSQL the constraint and the table. Hibernate's own warning with the message is silenced (`logging.level.org.hibernate.orm.jdbc.error=ERROR`, unless the application sets it).
- `/health/ready` answers `503` while the bound tenant does not exist and, until it has passed once, while a table or column is missing, an index is invalid (PostgreSQL) or a row has no identifier.

On MySQL, a plain read in a transaction can give the state from before another application's commit (`REPEATABLE READ`), so compare and change what `lock` returns, never an entity read before; and a lock on a key that has no row locks the gap around it, where PostgreSQL locks nothing.
