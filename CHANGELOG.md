# Changelog

What changed in each release of the `com.eolentislabs.eolent` artifacts, and what an upgrade asks of you. While the
version is `0.x`, a release may break things; every break is listed here ([stability](docs/stability.md)).

## Unreleased

<<<<<<< HEAD
**Changed:**
- **The default plural of a new entity is English:** a name ending in `s`, `x`, `z`, `ch` or `sh` gets `es` (`VATClass`: `VATClasses`), one ending in a vowel and `z` doubles it (`Quiz`: `Quizzes`), one ending in a consonant and `y` gets `ies` (`Category`: `Categories`), any other `s`. It was always `s`. An entity that is there keeps the plural it has; `--plural` still names another.
=======
**Fixed:**
- The one-shot migration (`eolent.data.migrate-only`, `./gradlew eolentMigrate`, `eolent migrations apply`) no longer starts the job scheduler. It could still hold a connection while the application closed, and MySQL's driver then logged a "Communications link failure" although the migration had succeeded. The export of the API description, which must not reach a database, does not start it either.
>>>>>>> origin/main

**Documentation:**
- **A tested example of a call to another system around a save** (`docs/integrations.md`, "A call between two commits"; code in `samples/outside-call`, not published): a booking confirmed at a supplier in two commits, the job that settles what was left in flight, and a test for each failure, on PostgreSQL and MySQL. The page also says that a `5xx` answer does not prove that the other side did nothing.

**Fixed:**
- `eolent entity add --attachments` on an entity that exists without files adds them; it stopped with "exists with other content" on the web definition.

**Added:**
- **Loading the data of an old application: the kernel part (hub `spec/load.md`, ADR 0045).** A new artifact, `eolent-kernel-load`, for a load program (never a web application that serves requests): it reads an old PostgreSQL or MySQL database or a folder of JSON files, follows the mapping file and creates the records through the application's own creates. New tables (`eolent_load_*`) come with the kernel's migrations. A writer may let a record through that breaks a named rule, which marks it; an empty value may get a default, an amount may be rounded, and the run says what it changed. Number series are raised above the old numbers before the first record is written (`SequenceAdmin.raise`; an application's own store of sequences has to implement it to load numbers), and old users are matched to those of the tenant through a users file that a person completes.
- **Bound-tenant entities (hub ADR 0017).** A manifest entity may be `boundTenant`: its class is a `BoundTenantEntity`, its table has no tenant column, and only the module's bound tenant (`eolent.bound-tenants.<module>`, or the built-in tenant of a single deployment) sees and writes its rows. See [configuration](docs/configuration.md#bound-tenant-entities). A manifest whose create of such an entity shares its permission with an operation of another entity is refused. A `boundTenant` job now needs the bound tenant of its module to be set.
- **A validation item takes named arguments** (`ValidationItem.arguments`), as in .NET: the `detail` of the item, and of an error of an imported row, is its message formatted with them, so a refusal can name the record it is about. They are not properties of the response, `toString` of an item names them without their values, and a message that cannot be formatted leaves the `detail` out; the log of that no longer holds the exception, whose text can quote a value. Code compiled against an earlier version has to be compiled again.
- **Import: the kernel part (hub `spec/import.md`, ADR 0041).** A module makes an `ImportAction` bean and answers `POST /api/v1/<things>/actions/import` with `ImportEndpoints.run`: it supplies the reading and validation of a row and the ordinary create use case, how the key is looked up and how linked records are found by name; the kernel checks both permissions, the limit of rows (`eolent.import.max-rows`, default 5,000), reports every wrong row, creates all rows or none and records one `import` entry with `count`. A manifest entity may say `"import": true`; it then needs the tenant permission `Module.Plural.Import`. The command line does not generate an import yet. No migration and nothing to do on upgrade.
- **Import: the kernel part (hub `spec/import.md`, ADR 0041).** A module makes an `ImportAction` bean and answers `POST /api/v1/<things>/actions/import` with `ImportEndpoints.run`: it supplies the reading and validation of a row and the ordinary create use case, how the key is looked up and how linked records are found by name; the kernel checks both permissions, the limit of rows (`eolent.import.max-rows`, default 5,000), reports every wrong row, creates all rows or none and records one `import` entry with `count`. A manifest entity may say `"import": true`; it then needs the tenant permission `Module.Plural.Import`. No migration and nothing to do on upgrade.
- **Import: the command line writes it.** `eolent import add <Module> --entity <Entity>` (MCP tool `add_import`) gives an entity that exists `POST /api/v1/<plural>/actions/import`, its permission `<Module>.<Plural>.Import` and a test; `entity add` and `module add` give a new entity the same by default when it has `--ui` and a create (`--import`, `--no-import`; the `import` argument of `add_entity` and `add_module`). A row names a linked record by its id, its key or its name and a row whose key exists is skipped ([docs/import.md](docs/import.md)). The web definition says `import`; the screens for it need the `@eolent/web` release after `0.2.0-alpha.20`.
- **Long text: the field type `text`.** `entity add` and `module add` accept `name:text` for a string of up to 20,000 characters, or `name:text:<n>` up to 40,000 (`string` keeps its 4,000). The API refuses a longer value (`400 Eolent.Validation`, an item `Eolent.Validation.TooLong` at the field), the column is `text` (`mediumtext` on MySQL), and a list leaves the property out of its items (`<Entity>ListItem`; hub `spec/api-conventions.md`). Such a field never names a row and is no key.
- **Groups of fields:** the field option `group=Title` (and `group` in the MCP tools) puts fields into sections of the form and the record page.
- **`409 Eolent.Duplicate`:** a unique violation that no code of a module answers was `500`. It is now `409`, with the message in all 12 languages, and it names `properties` when all of them are in what the operation answers; a unique rule of tenant data without the tenant stays `500` in a multi deployment. The kernel reads the rule from the database's catalogue (`UniqueRules`); `UniqueViolationException` also carries `tableName`. A table an entity owns beside its own (a second table, an element collection, the link table of a many-to-many) counts as its own: a rule of it with neither the tenant nor the key of the owning row speaks of another tenant and stays `500`.
- The screens of an entity made with `--delete` are written for a soft delete (`softDelete` in the definition), and `entity soft-delete` changes written screens too. Screens of long text, of groups and `entity soft-delete` of screens need `@eolent/web` 0.2.0-alpha.21 or later.
- On MySQL, a tenant-scoped entity kept in more than one table (`@SecondaryTable`) starts: Hibernate had no name for the type of `tenant_id` in the temporary tables it makes for such an entity.
- **Import: a row names a department by its name** (hub `spec/import.md` section 4): `department` instead of `departmentId` for a record owned by a department, among the active departments the caller may name. New in the kernel: `DepartmentNames` with `NamedDepartment` (the identity module provides it) and `ImportReferences.department` for the references of an import; the command line writes it for an entity with `--owned department`. A `DepartmentStore` of your own now needs `findActiveByNames`.
- **A row of an import that holds a property twice** (in one or two spellings) is `Eolent.Validation.Invalid` on the last spelling, instead of keeping the last value.
- **New in the unit of work:** `UnitOfWork.runBatch` runs many use cases, each with its own unit of work, in one transaction that keeps all or nothing; `BatchRollback.register` undoes what a transaction cannot, and the files module uses it. `AuditTrail.recordImport` adds the entry of an import. `@EolentOperation` has `alsoRequires` and `dryRunUnkeyed`.

**Upgrade:**
- Hibernate's logger `org.hibernate.orm.jdbc.error` is off unless the application's settings turn it on: it logs the database's message of a refused statement, and that message holds values a client sent. Failures still reach the caller as exceptions.
- **Breaking, only for an application whose requests or responses have a Kotlin yes/no property that starts with `is`:** `val isOpen: Boolean?` is now `isOpen` in JSON and in the OpenAPI description; it was `open`, against the entity's own definition. A client that reads `open` reads `isOpen` instead; a web project generates its client again. A property named with `@JsonProperty` keeps that name, and an application that added `@JsonProperty("isOpen")` as a workaround may remove it.
- **Breaking, only for an application that publishes an event whose data class has such a property without `@JsonProperty`:** subscribers and webhook receivers read `isOpen`; it was `open`. Events already waiting in the outbox keep the old name, so a subscriber accepts both until they are delivered.
- **An event with a sensitive property that starts with `is`** (listed in the entity's `sensitiveProperties`) is refused now with an `InvalidEventException` when it is published, as any other sensitive property. It went out under its short name before: take it out of the event's data.
- An application that constructs `EventEnvelopeFactory` with a mapper of its own passes a `JsonMapper` (it was `ObjectMapper`).

**Added:**
- An entity no longer needs a text field (`eolent entity add`, `module add`, `add_entity`). A row is named by the first required text field a client writes, else by the first optional one (a field of fixed values only when there is no other); without a text field by the `--key` when it is a number, else by a short id, the last eight hexadecimal digits of its id. The list searches what names the row: a number key as text (and lists by it), a short id from four characters on (and lists newest first). An optional text field filters and searches but does not sort. The entity's definition says `display` (the key, or `id`) when there is no text field, which `@eolent/web` needs from the version this repository pins in `react-ref.txt`; its screens for such an entity come with the release after `0.2.0-alpha.20`.

**Changed:**
- **A name of two words has a hyphen in its path, an abbreviation being one word** (hub `spec/api-conventions.md` section 2): a new entity `VATRate` is at `/api/v1/vat-rates/{vatRateId}`; before it was `/api/v1/v-a-t-rates/{vATRateId}`. Names such as `PartyCustomer` already had the hyphen. An entity that exists keeps its path and its id, and every command on it (`entity add` again and the web definition included) reads them from its manifest.
- A new entity whose code would not build (a name such as `String`, `Entity` or `Field`, or a name or plural that is a keyword of Kotlin) is refused before anything is written.
- A generated `<Plural>.kt` has `validateCreate`. Running `entity add` again for an entity made by an earlier release stops on that file; `import add` adds the method itself.
- A server field never names a row, so `name:string:required:server` is accepted next to a field a client writes. An entity whose fields are all server fields is refused.

**Fixed:**
- A generated entity with a secret field and the soft delete now answers `deletedAt` and `deletedBy`, also after `entity soft-delete`; its generated test failed. An entity generated before: add the two properties to the answer class in `<Plural>Controller.kt`.
- The data of a published event kept the same fault: a Kotlin property `isOpen` was written as `open`, and a sensitive property that starts with `is` was not recognised and got out under the short name. The check now refuses it.
- A generated entity with a field such as `isOpen:bool` answered it as `open`, so clients and screens did not find it.
- A webhook delivery resent while its attempt was still being recorded (status `delivering`) was answered as accepted and never sent again. It is now sent once more after that attempt ends, whatever its outcome.

**Tests:** the generated API test checks that every field of the entity is in the answer under its own name.

## 0.2.0-alpha.20

No change of its own: the version is raised with eolent-dotnet and eolent-react (hub ADR 0024). Since `0.2.0-alpha.19` only documentation changed (the getting started page and the status line of `AGENTS.md` point at `0.2.0-alpha.19`).

**Upgrade from `0.2.0-alpha.19`** (once `0.2.0-alpha.20` is on Maven Central; until then keep `0.2.0-alpha.19`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.20` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.20 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.20`, then `npm install` and its tests.
- Nothing else to change when upgrading.

## 0.2.0-alpha.19

The principal lookup for other modules, a business-rule 403 for modules and soft delete conformance, on the same version as eolent-dotnet and eolent-react.

**Upgrade from `0.2.0-alpha.18`** (once `0.2.0-alpha.19` is on Maven Central; until then keep `0.2.0-alpha.18`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.19` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.19 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.19`, then `npm install` and its tests.
- **Breaking, only for a module that implements `PrincipalStore` itself** (the store in `eolent-identity-application`): `activeUsers` is replaced by `byIds(ids, activeUsersOnly)`. The kernel's own `JdbcPrincipalStore` is updated; an application that uses the Identity module as shipped changes nothing. Before and after: `activeUsers(ids)` becomes `byIds(ids, activeUsersOnly = true)` (with `false` it answers any kind and status).
- Nothing else to change when upgrading.

**Added:**
- `PrincipalLookup` in `eolent-identity-contracts` (the .NET module's `IPrincipalLookup`): `get`, `getMany` (any number of ids, any status of the tenant) and `search` by name (active users only, an opaque cursor and the total), over the same query as `GET /api/v1/user-lookup`. A display name that contains `@` counts as no name; a cursor is accepted only for the query it was issued for. Tested on PostgreSQL and MySQL.
- The conformance host has an agent of tenant A for the soft delete category (deletedBy is the agent's own id), and the hub pin moved to the hub change that checks it.

**Changed:**
- A module error code may have status 403, a rule of the module (hub `spec/error-format.md` section 2); `403 Eolent.Forbidden` stays the platform code for a missing permission, and a platform code still cannot be used by a module. The manifest check and `ModuleException` accept it.
- `PrincipalStore.activeUsers` is replaced by `byIds` (see the upgrade notes).

**Tests:** a soft delete stamps `deleted_by` for an entity that is not owned.

## 0.2.0-alpha.18

Undo a delete: soft delete in the Kotlin stack (hub ADR 0039, `spec/soft-delete.md`), on the same version as eolent-dotnet and eolent-react.

**Upgrade from `0.2.0-alpha.17`** (once `0.2.0-alpha.18` is on Maven Central; until then keep `0.2.0-alpha.17`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.18` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.18 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.18`, then `npm install` and its tests.
- Nothing changes for an application that has no soft deleting entity: no entity is soft until you convert it. To keep a deleted row of an existing entity (hidden, restorable, purged after the retention period), run `eolent entity soft-delete <Module> <Entity>`; it writes the migration for both databases. A new `entity add --delete` is soft from now on; pass `--hard-delete` for the old delete.
- Spring Boot moved to 4.2.1 and the other build dependencies listed under Changed; an application that pins its own versions of them may want to follow.

**Added:** soft delete.
- Data layer (kernel-data): `SoftDeletable` rows with `is_deleted`, `deleted_at` and `deleted_by`, an automatic Hibernate filter `eolentSoftDelete` next to the tenant filter (a find by id hides a deleted row too), a delete turned into the flag (who and when), restore and purge (`SoftDeleteOperations`), audit entries `restore` and `purge`. Only `SoftDeleteViews.including` lifts the filter, and bulk queries spare deleted rows. Tested on PostgreSQL and MySQL.
- The list of deleted records: `filter[deleted]=true` lists them, for a caller that holds the Restore or Purge permission (403 otherwise, 400 for more than one value).
- The retention setting `Jobs.SoftDelete.RetentionDays` (default 30; 0 purges at once) and the daily host job `Jobs.SoftDelete.Purge` (04:00 UTC, run permission `Jobs.HostSoftDelete.Purge`), which purges per entity and tenant in batches of 500 and fails, to be retried, when rows are left. The host checks at start that every manifest entity with `softDelete: true` has a `SoftDeleteTarget` bean and the other way round.
- The sample module `notes` of the conformance host is soft deleting, with its messages in every language.
- Command line: `eolent entity add --delete` writes a soft delete (row class, target bean, restore and purge, their permissions and operations, `softDelete: true` in the manifest, the columns and an index in the migration for both databases, the deleted list and a generated API test); `--hard-delete` keeps the old delete and is refused alone; `eolent entity soft-delete <Module> <Entity>` converts an existing delete (it checks every line before it writes, a repeat changes nothing, and files with Windows line ends are matched and keep them).
- MCP server (`eolent mcp`): the tool `soft_delete_entity` and the argument `hardDelete` of `add_entity` (19 tools; `hub-ref.txt` moved to the hub's soft delete tools).

**Changed:**
- `PrincipalDirectory.contacts` accepts any number of ids and looks them up 200 at a time; it threw above 200 before.
- The published artifacts are 51, not 42 (docs and AGENTS.md count them as `check-publication.py` does).
- Dependencies: Spring Boot 4.2.0 to 4.2.1, springdoc 3.2.1 to 3.3.0, Jollyday 2.25.0 to 2.26.1 (public holiday data), AWS SDK S3 2.46.7 to 2.61.5, detekt 2.0.0-alpha.7 to 2.0.0-alpha.8, with the other updates of the Gradle minor and patch group.
- CI only, no product behaviour: a `registry` job checks the kernel's nine manifests against the hub's API path registry (a duplicate or shadowed route, a duplicate operationId, permission, event or error code, or a reserved name fails it), on every pull request; the generated-application jobs also build a hard deleting entity; `KDoc` of the record secrets beans and the contract of `RecordFiles.add` (a caller must let the exception end the unit of work) were corrected.

## 0.2.0-alpha.17

Fixes `0.2.0-alpha.16`: the kernel's names-only people lookup moved from `GET /api/v1/people` to `GET /api/v1/user-lookup`, on the same version as eolent-dotnet and eolent-react. `0.2.0-alpha.16` of the kernel, Kotlin and React stays published with the broken path; use `0.2.0-alpha.17`.

**Upgrade from `0.2.0-alpha.16`** (once `0.2.0-alpha.17` is on Maven Central; until then keep your current version):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.17` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.17 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.17`, then `npm install` and its tests. `PersonPicker` needs a backend at `0.2.0-alpha.17`.

**Changed:** the people lookup moved from `GET /api/v1/people` (0.2.0-alpha.16) to `GET /api/v1/user-lookup`, because it collided with the people resource of the Parties module (a host that mounted Identity and Parties together failed to start on alpha.16). The operationId `identityPeopleList`, the permission `Identity.People.Read`, the `peopleLookup` capability, the query parameters and the response `{ id, displayName }` are unchanged; only the path differs.

## 0.2.0-alpha.16

Outgoing and inbound mail, the people lookup and twelve languages for the platform messages, on the same version as eolent-dotnet and eolent-react.

**Upgrade from `0.2.0-alpha.15`** (once `0.2.0-alpha.16` is on Maven Central; until then keep `0.2.0-alpha.15`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.16` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.16 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.16`, then `npm install` and its tests.
- The mail module is optional, but a host that has it does not start without a key ring (`eolent.secrets.*`); see the first entry below. Its migrations `V1` and `V2` create the mail tables.
- A tenant administrator sees `Identity.People.Read` among the permissions of the Everyone role; nothing is to be granted.

**Added:** the platform messages (the kernel, Identity, Jobs, Tenants, Files and the conformance host's registers) in ten more languages: German, Spanish, French, Italian, Brazilian Portuguese, Polish, Dutch, Slovak, Japanese and Simplified Chinese, so the kernel loads all twelve (it listed English and Czech in code). The new texts are machine drafts, not yet reviewed. Czech for the Jobs module is complete. CI checks the language files against English (job `languages`, the hub's `check-cultures`). `react-ref.txt` moved to the kit with the same languages.

**Changed:** CI only, no product behaviour: the fetch of the React kit's platform description is retried after a brief error, `hub-ref.txt` and `dotnet-ref.txt` moved, and the sample jobs run the hub suite with its files in parallel again. A test now pins that the deploy command does not add a second scheme to an address that has one.

**Changed:** `eolent new` installs `eolent-mail` in the application it generates (step K0-e of the Kotlin add-on plan): the dependency and the catalog entry are in the template, the module creates its tables with the application's other migrations, and the generated `AGENTS.md` says how to queue a message, which settings point the relay and how to catch mail with `deploy/compose.mail.yaml` in development. An application generated earlier adds one line, `implementation("com.eolentislabs.eolent:eolent-mail:<version>")`, to use it. **A host with the mail module does not start without a key ring** (`eolent.secrets.*`: the SMTP password is a secret setting): a generated application has `deploy/new-key.sh` and its dev and local-idp profiles carry a development key; make a key before the first production start (`DEPLOYMENT.md`, "The key ring of secret settings"). The mail module is optional: an application without it still starts, and `MailSender` then validates the message and answers `NOT_AVAILABLE`.

**Added:** the contracts other modules need (step K0-d of the Kotlin add-on plan, as in eolent-dotnet): `PrincipalDirectory` and `PrincipalContact` in `eolent-identity-contracts` (the active holders of a role by name, and the contacts of active users, without a made-up `.invalid` address); `RecordLinkSigner` in `eolent-kernel` (`links` package: `sign`, `verify`, `RecordLink`, `RecordLinkStatus`, over the deployment's key ring, one purpose per link; `UnavailableRecordLinkSigner` where there is no key ring); and the new artifact `eolent-files-contracts` with `RecordFileService`, `FileOwner`, `FileUpload`, `RecordFile`, `FilePage` and `OpenedRecordFile`, so that another module attaches, lists, opens and removes the files of its records without depending on the files module's classes. `FileOwner`, `FileUpload`, `FilePage`, `FilePosition` and `FileSort` moved to the contracts; the old names in `eolent-files-application` are type aliases, so no code changes.

**Added:** inbound mail (hub ADR 0035, `spec/mail.md` section 7; step K0-c of the Kotlin add-on plan): the neutral `InboundMailMessage` and `InboundMailHandler` in `eolent-kernel`, and in `eolent-kernel-web` the helper `InboundMail.endpoint(...)` (an incoming webhook that reads the payload through a provider adapter, validates the neutral message and calls the handlers, with the message id as the event id), `NeutralInboundMailAdapter` and `PostmarkInboundMailAdapter`, and a third way to verify an incoming webhook, `IncomingVerification.Basic(user)` (HTTP Basic credentials from the `Authorization` header, compared in constant time with the endpoint's secret setting). A handler that throws a validation error now answers `400` with its problem instead of a 500. The sample host claims the conformance capabilities `inboundMail` and `inboundMailBasic`.

**Added:** copies and attachments in outgoing e-mail (hub ADR 0032, `spec/mail.md` section 1; step K0-b of the Kotlin add-on plan): `MailMessage` gets `cc`, `bcc` and `attachments` (`MailAttachment(name, contentType, content)`), the same contract as eolent-dotnet; a blind copy is a recipient of the SMTP envelope only, attachments are stored with the message and erased when it ends, and the sample host claims the conformance capability `mailRich`. **Upgrade:** the mail module's migration `V2` adds three columns and the table `eolent_mail_attachment`; it runs with the module's own schema history.

**Added:** outgoing e-mail (hub ADR 0027, `spec/mail.md` sections 1 to 6; step K0-a of the Kotlin add-on plan), the same contract as eolent-dotnet's `Eolent.Mail`. The kernel has `MailSender`, `MailMessage` and `MailLimits` (`com.eolentislabs.eolent.kernel.mail`); an application without the mail module gets a sender that validates and queues nothing. The new module `eolent-mail` queues a message in the caller's unit of work with an idempotency key per tenant, sends it after the commit over SMTP with STARTTLS (Angus Mail behind the module's own transport), retries temporary failures, ends a message with a reason from a closed list, publishes `mail.message.sent` / `mail.message.failed` (and `mail.host-message.*`) without any address, and prunes ended messages with the host job `Mail.Messages.Prune`. Settings `Mail.Smtp.*` (the password is a secret setting) and `Mail.Sender.*`; the properties are `eolent.mail.*`; the relay is the outgoing client `mail` (`EolentHttpClients.addressPolicy`), so a relay on a private network needs `eolent.outgoing-addresses.clients.mail.allowed-networks`, and `eolent.mail.trusted-authorities` / `eolent.mail.check-certificate-revocation` serve a relay with a certificate from a private authority. The conformance sample claims `mail`. Copies and attachments are the next entry above (K0-b); inbound mail, the principal directory and the record link signer follow. See `docs/mail.md`. Angus Mail and Jakarta Mail API are EPL-2.0 / GPL-2.0 with the Classpath Exception: named exceptions in `license-ignored-packages.json`.

**Changed:** `hub-ref.txt` moved to the hub commit `17034419a3c75876b0140c6f6fe4081f77330cbe`, which adds the conformance categories everyone role and people lookup, and the sample host's conformance jobs run them (multi and single, both databases): the fixtures claim `everyoneRole` and `peopleLookup`, tenant A's user holds the permissions of the users and roles operations (not the restricted job's), and the sample seeds a disabled user of tenant A for the lookup's disabled caller. New development setting `eolent.identity.seed[n].disabled` (a seeded user created disabled; default `false`; refused together with `administrator`; a user that exists already keeps its status, so run against a fresh database). No product behaviour changed.

**Added:** the people lookup `GET /api/v1/people` (`identityPeopleList`; hub `spec/permissions.md` section 2, "Picking a person"; plan `people-picker`, step P3): the active users of the current tenant as `{ id, displayName }` and nothing else (no address, status or role), for picking a colleague. It is a list operation (`limit` 1 to 200, default 50; `cursor`; `sort` only `displayName`, ascending; `includeTotal`; `q` searchable; no filter). `q` matches the display name only, without regard to case, never an e-mail address; a display name that contains `@` counts as no name (never matched, returned with `displayName: null`), and a user with no name is returned only when `q` is empty. The order is the masked display name by Unicode code point (no case folding, no locale; PostgreSQL `COLLATE "C"`, MySQL `utf8mb4_0900_bin`; unnamed last), then the id: the same on both databases and on eolent-dotnet. It needs the new permission `Identity.People.Read` (tenant scope, `heldByEveryone: true`, **no parent**, so a grant of the group `Identity.Users` never includes it): every active user of a tenant holds it through the Everyone role, an invited or disabled user and an agent not explicitly granted it do not. No name is written to a log, event or audit entry. `hub-ref.txt` moved to the hub commit `cb6b808a7a558baaa6111af8d516008d71f1fde3` (moved again by the entry below; the manifest schema copy changed with it). The React kit does not describe the operation yet (step P4); the comparison with the kit ignores a host operation the kit does not have, so `pending.txt` does not list it.

**Upgrade:** a tenant administrator now sees `Identity.People.Read` among the permissions of the Everyone role; nothing is to be granted.

## 0.2.0-alpha.15

The built-in Everyone role, on the same version as eolent-dotnet and eolent-react (the .NET kernel also gets `WithResponseDescription` for declared error responses; nothing changes here for it).

**Upgrade from `0.2.0-alpha.14`** (once `0.2.0-alpha.15` is on Maven Central; until then keep `0.2.0-alpha.14`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.15` and the SHA-256 of the launcher jar, which `docs/getting-started.md` gives once the version is published).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.15 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.15`, then `npm install` and its tests.
- A client that lists the roles of a tenant sees one role more than before (the built-in Everyone role).

**Added:** a permission declaration can set `heldByEveryone: true` (hub ADR 0038, plan `everyone-role`, step E3, part 1: the declaration and its checks; the role itself follows). A manifest is refused at load when a host permission sets it, when the permission is not on the list of the hub's `spec/permissions.md` section 2 (`Identity.People.Read` only; `EveryonePermissions.LIST`), or when an operation that is not a GET on a `boundTenant` entity uses such a permission. `hub-ref.txt` moved to the hub commit that has the property; the manifest schema copy changed with it.

**Added:** the built-in Everyone role is evaluated (hub ADR 0038, step E3, part 2): every **active** user of a tenant holds the tenant permissions whose declaration sets `heldByEveryone`, with no grant, assignment or stored row; an invited or disabled user holds nothing, and a host principal never does. `AccessEvaluator` computes it at check time (no query while no installed module declares such a permission); `GET /api/v1/me/access` lists it among `permissions`. An agent still needs an explicit grant: it holds the intersection of its user's permissions (which now include the Everyone ones) and what was granted to it. **For code that implements `RoleGrants` (an implementation that knows the tenant's users must override `isActiveUser`; the false default keeps existing code compiling but would make every active user lose the Everyone permissions):** the interface gets `isActiveUser(tenantId, userId)`, false by default; `IdentityRoleGrants` answers it from the user's row (kind user, status active) and `ExternalRoleGrants` delegates to it, so with an external grant source an Everyone permission is answered locally, with no call to the source and no cache, and a source outage (`503`) does not block it; every other check still answers `503`. No production manifest declares the property yet.

**Added:** the roles API shows the built-in Everyone role (hub ADR 0038, step E3, part 3): `GET /api/v1/roles` lists it (as if created at the epoch: first when sorted by `createdAt`, last when descending; `totalCount` counts it), `GET /api/v1/roles/{id}` reads it by the fixed id `e0000000-0000-4000-8000-000000000001` (the value the hub contract fixes; the same on every stack), and its `permissions` are those the installed modules declare as held by everyone (none today). The role response has a boolean `isEveryone`, true only for Everyone (as `isAdministrator` is for the administrator role), as eolent-react's `platform.v1.json` describes it. It is read-only like the administrator role: `PATCH`, `DELETE`, granting and revoking a permission, and giving or taking it from a user answer `409 Identity.Roles.SystemRole` (the code's texts now speak of both built-in roles). The name Everyone is reserved for it, as the administrator's is. A tenant that already has a role of its own named Everyone keeps it; nothing is renamed.

## 0.2.0-alpha.14

The command line deploys to a hosting Console (`eolent login`, `eolent logout`, `eolent deploy`, and the MCP tools `login_status` and `deploy`), actions on a whole collection (with a button on the list screen), a new permission for giving a new address when a sign-in is reset, and the reason of a refused sign-in in the log. This release brings the Kotlin stack to the version of eolent-dotnet and eolent-react, which are already at `0.2.0-alpha.14`.

**Upgrade from `0.2.0-alpha.13`** (once `0.2.0-alpha.14` is on Maven Central; until then keep `0.2.0-alpha.13`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.14` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.14 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.14`, then `npm install` and its tests.
- Reset of a sign-in with a new e-mail address: only a caller who holds `Identity.Users.ResetSignIn.NewAddress` may give one (the tenant administrator role holds it; see the entry below). Grant it on purpose to any other role that needs it.

**Changed:** `hub-ref.txt` moved to the hub commit that adds the conformance category sign-in reset (no hub copy changed), and the sample host's conformance jobs run it: they claim `signInReset` and seed two users of tenant A (an administrator and a delegate). No product code changed.

**Changed:** the generated application's `DEPLOYMENT.md` and `AGENTS.md` say how to deploy to a hosting Console with `eolent login` and `eolent deploy`, and what the `login_status` and `deploy` tools expect of an agent.

**Added:** the command line deploys: `eolent login <Console address>`, `eolent login status`, `eolent logout` and `eolent deploy` (hub tool contract `login_status` and `deploy`; `hub-ref.txt` moved to the commit that has them), and the MCP server's tools `login_status` and `deploy`, so that an agent in a Kotlin application can put it online at a hosting Console. It works as eolent-dotnet's does and shares its `~/.eolent/credentials.json`. Signing in needs a person at a browser, so there is no tool for it; `deploy` never takes a secret's value from an argument. Two `eolent deploy` runs at once on one sign-in can both renew a rotating refresh token, and the second may be refused: run `eolent login` again then.

**Added:** `eolent action add <Module> <Entity> <verb> --collection --response <Record>` (tool `add_action` with `collection: true`; hub plan `collection-actions-and-failure-kinds`, decisions 1 and 2, step F5) writes an action on a whole collection: `POST /api/v1/<plural>/actions/<verb>` (a literal path, for example `POST /api/v1/products/actions/sync`) with its own `operationId`, the permission `<Module>.<Plural>.<Verb>`, the manifest operation, the use case `<Entity><Verb>Action` (its `run` takes the request only and returns the record), its bean and controller, and a test with and without the permission. The record is required (`--response entity` is refused: there is no one row to answer with), the action answers `200` (a `202` is written by hand), and a verb is a row action or a collection action of an entity, never both. Without `--collection` nothing changes.

**Added:** the reason of a refused sign-in is in the log. The identity module still answers every refusal with the same plain `401`, but the logger `com.eolentislabs.eolent.identity.application.SignInResolver` now writes one info line per refused request, `Sign-in refused: reason=<code> issuer=<iss> tenant=<id> user=<id or ->`, with the codes `no-user`, `address-not-verified`, `user-disabled`, `other-issuer`, `address-taken`, `subject-unusable` and, while a change of identity provider is on, `former-issuer-until-passed`, `former-issuer-not-bound`, `former-issuer-administrator-not-listed` and `former-issuer-user-not-active`. No address, subject, name or token is written and there is no setting ([why a sign-in was refused](docs/configuration.md#why-a-sign-in-was-refused)). `SignInResolver` takes an optional `logger` as its last parameter.

**Changed:** the reset of a sign-in gives a new e-mail address only to a caller who holds the new permission `Identity.Users.ResetSignIn.NewAddress` (hub plan `reset-new-address-permission`, ADR 0037 decision 6 as amended), not to "a user who holds the tenant administrator role"; the "holds every tenant permission" stand-in is gone. The permission is declared by the identity module for the tenant scope with no `parent`, so granting the group `Identity.Users` never includes it; it has to be granted on its own, and only by a caller who holds it (ADR 0011). A caller without it who sends an `email` that differs from the user's current address (the same address is no change) gets `403 Eolent.PermissionNotHeld` with an item at `/email` naming it, after the operation permission (`403 Eolent.Forbidden`), the unknown user (`404`) and the permissions of the user's roles the caller lacks (`403`), and before the `409`s. An agent passes only when it was granted the permission itself. **Upgrade:** the tenant administrator role holds the new permission (computed, so also administrators made before the upgrade, with no stored grant); no other role does, and none gets it by an upgrade. Nothing changes for who can give a new address; a deployment that wants another role (a help-desk role, say) to give one grants the permission to it on purpose, knowing that whoever controls the new address then signs in as that person. The description of `identityUsersResetSignIn` names the permission instead of the role.

**Changed:** the description of `identityUsersResetSignIn` (module manifest and OpenAPI `409`) now reads as the .NET one; no code or status changed.

## 0.2.0-alpha.13

Own records (rows that belong to a person or a department, hub ADR 0034), a change of identity provider that keeps the people (hub ADR 0037), files in an S3-compatible bucket with a deployment kit that backs the files up, and two fixes: a repeated unique value is a `409`, and the group-mapping report is complete.

**Upgrade from `0.2.0-alpha.12`** (once `0.2.0-alpha.13` is on Maven Central; until then keep `0.2.0-alpha.12`):
- **`eolent action add … --collection --ui`: the button for it on the entity's list screen** (decision 3 of the collection-actions plan). After the files are written the command runs `eolent-web collection-action` (needs the web project, Node.js 22.18 or later, the entity's screens from `entity add --ui` and `@eolent/web` 0.2.0-alpha.14 or later; `EOLENT_WEB_PACKAGE` names another). Refused before anything is written without `--collection`, for a request with a required property (the button sends it empty) or without the screens. CLI only: the `add_action` tool has no `ui` yet (it needs the hub's tool contract first).
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.13` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- Code that builds the identity module's own beans, or the department membership, by hand: see the two **Breaking** notes below (the constructors of `UserQueries`, `SignInSettings`, `UsersController` and `IdentityDepartmentMembership`, and the bean `eolentIdentitySignInCheck`). An application that uses the modules as they come needs no change.
- `eolent-files-infrastructure` now brings the AWS SDK for Java v2 (`software.amazon.awssdk:s3`, Apache-2.0); nothing changes for a deployment that keeps its files in a folder.
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.13 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.13`, then `npm install` and its tests.
- Optional: an entity made earlier keeps its use case and tests; the `409` for a repeated unique value and the owner block of the screens come from running `entity add` again (see the entries below).

**Added:** a change of identity provider that keeps the people (hub ADR 0037, plan `change-of-issuer`). `eolent.identity.sign-in.former-issuer.{issuer,until,administrators[n]}` names the issuer people are bound to now, an end date at most 90 days ahead and the addresses of the tenant administrators who may move. While it is on, a user bound to exactly that issuer moves to the token's issuer and subject at their first sign-in, in one transaction, when the new issuer marks the address as verified and it is theirs, the user is active and, for a tenant administrator, the address is listed; the id, roles and name stay, the audit entry carries the old and the new issuer and subject, and `identity.user.moved` (`{userId}`) is published. The host refuses to start with only one of issuer and end date, an end date more than 90 days ahead, a former issuer equal to `eolent.jwt.issuer-uri` or a key set without `issuer-uri`, and starts with a warning when the end date has passed or no administrator is listed. The user representation has `awaitingMove` and the list the filter `filter[awaitingMove]=true|false`. New `POST /api/v1/users/{userId}/actions/reset-sign-in` (permission `Identity.Users.ResetSignIn`, an optional `email` that only a tenant administrator may give) takes a person's issuer and subject away and invites them again with the same id and roles; guarded like a grant (`403 Eolent.PermissionNotHeld`), `409` `Identity.Users.ResetSelf`, `Identity.Users.ResetDisabled`, `Identity.Roles.LastAdministrator` and `Identity.Users.EmailTaken`; audited with the old and new address; publishes `identity.user.sign-in-reset` (`{userId, emailChanged}`). **Breaking for code that builds the identity module's own beans:** the constructors of `UserQueries` and `SignInSettings` gained defaulted parameters, `UsersController` takes `IdentityProperties`, and the bean `eolentIdentitySignInCheck` takes two more parameters.

**Fixed:** the description of `POST /api/v1/users/{userId}/actions/reset-sign-in` declares the `409` it answers and names its four codes (`Identity.Users.ResetSelf`, `Identity.Users.ResetDisabled`, `Identity.Roles.LastAdministrator`, `Identity.Users.EmailTaken`), in the operation's description in the module manifest and in the API description; the behaviour is unchanged. The comparison with eolent-react's `platform.v1.json` ignores problem statuses the reference does not list, so no ahead entry is needed.

**Added:** own records in the command line (hub ADR 0034). `eolent entity add <Entity> --module <Module> --owned person|department` (and `module add`) writes an entity whose rows belong to a person (`owner_user_id`) or to a department of the tenant (`department_id`, a field `departmentId` that a client names): the row class extends `PersonOwnedEntity` or `DepartmentOwnedEntity` with its filter and `writeAllPermission`, the manifest gets `recordAccess` and the permissions `<Module>.<Plural>.ReadAll` and `.WriteAll`, the migration adds the nullable column and an index, and the generated test proves a second person gets 404. It refuses a field named like the owner column, `--owned department` with `--no-create` or `--server departmentId`, and a lookup. The kernel gains `RecordOwnership.chooseDepartment` and `giveAway` (the contract's refusals for the department of a new or changed row) and `DepartmentMembership.isActive` (default false; the identity module answers it), which the generated use case of a department-owned entity calls. The MCP tool `add_entity` does not take the option until the hub's tool contract lists it. **Breaking for code that builds the identity module's department membership itself:** the constructor of `IdentityDepartmentMembership` takes a third parameter, the `DepartmentStore`, which it uses to answer `isActive`; the module's own configuration is unchanged.

**Added:** the screens of own records have what they need from this stack (hub ADR 0034; eolent-react `@eolent/web` reads the `owner` block). `GET /api/v1/me/access` returns `userId`, the caller's own user record in the tenant (the id `ownerUserId` carries on the rows they create; an agent has the id of the user it acts for), and leaves it out for a host principal that acts within a tenant; the description of the operation is unchanged (its response is not typed). `eolent entity add --owned` declares the owner column (`ownerUserId` or `departmentId`) as a list filter (`filter[ownerUserId]=<id>[,<id>]`, any of), so that _Mine_ can be a filter of the server, and writes the web definition with an `owner` block (`rule`, `readAllPermission` `ReadAll`, `writeAllPermission` `WriteAll`) and without the owner's property among `fields` (a department-owned entity's plain `departmentId` field is replaced by the block); the generated test proves the filter. A web project made earlier keeps working; rerun `entity add` or edit `modules/<module>/entities/<Entity>.json` by hand to get the block. The conformance host's `registers` and `tickets` lists filter by `departmentId` and `ownerUserId`.

**Added:** the deployment that `eolent new` writes keeps and backs up the files of records. `deploy/compose.yaml` mounts a volume `files` at `/files` (`EOLENT_FILES_FOLDER`, owned by the host's unprivileged user through the Dockerfile) and passes the bucket settings (`FILES_S3_*` in `deploy/.env`); `backup.sh` writes `<dump>.files` (the checksum and path of every row of `eolent_files`) and copies the files that have a row into `deploy/backups/files`, checking each; `restore-drill.sh` prints PASS only when every file the restored rows name is there with the right checksum; `restore.sh` checks the files before it drops anything (`--without-files` restores anyway) and puts them back on the volume. With a bucket the files are not in the backup, and the scripts say so. `tools/cli/check-deployment-kit.sh` proves it on both databases: files written by the host's user, a backup, the drill, a damaged and a missing copy, and the same SHA-256 after the volumes are deleted and restored ([deployment guide of a generated application](docs/files.md)).

**Added:** files in an S3-compatible bucket. `eolent.files.s3.bucket` (with `endpoint`, `region`, `prefix`, `path-style`, `access-key`, `secret-key`) selects `S3FileStore` instead of the folder; naming both stops the start. The files are then not in the database backup, and the bucket needs its own versioning, the rule that expires noncurrent versions and the rule that aborts incomplete multipart uploads ([files](docs/files.md)). `eolent-files-infrastructure` now depends on the AWS SDK for Java v2 (`software.amazon.awssdk:s3`, Apache-2.0).

**Fixed:** a create or change that repeats a unique value is a `409`, not a `500`. For an entity made with `--key <field>`, `entity add` and `module add` write the use case so that the unique index's refusal becomes a `409 <Module>.<Plural>.<Field>Taken` (for example `Contracts.Contracts.ContractNumberTaken`), the same whether or not the caller sees the row that has the value (hub `spec/record-access.md` rule R4), declare the code in the manifest's `errors`, and write its title and detail in `i18n/en.json` and `i18n/cs.json`, so the web form shows a message instead of "Something went wrong". The generated tests no longer break on an entity with both `--key` and `--owned` (or whose key is its naming field): each test gives its rows a text of its own, the key test reads as the system and sends the repeat through the API (a 409 with the code), and a new test proves the 409 for a row the caller cannot see. An application made earlier keeps its use case and tests; to get the 409, run `entity add` for an entity in a new module or copy the `keyed` function of a new application's use case. Only a mirror (`--no-create --no-update`) keeps the raw unique violation of its store. The Czech texts keep the English field words („Hodnota „contract number“ je již použita“): the application's author translates them. `entity add` refuses a key whose unique index name (`ux_<table>_<key column>`) is over 63 bytes (PostgreSQL cuts longer names, so the 409 would not match), before anything is written.

**Fixed:** `GroupMappingRecorderService.flush()` also waits (at most five seconds) for a batch the background thread already took off the queue, so the report of the mapping read right after it shows every group of a token. Before, a report could show part of a token's groups, and `GroupMappingApiTest` failed now and then on CI.

## 0.2.0-alpha.12

An outside service's failure is one type with four kinds, in `eolent-kernel` so the application layer can decide, and a generated application's application layer may no longer depend on `eolent-kernel-http`. The command line writes mirrors of an outside service (natural keys, server fields, `--no-create --no-update`) and row actions. Every list of the kit exports to Excel with the names of linked records. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.12`; the command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.12`.

**Upgrade from `0.2.0-alpha.11`** (once `0.2.0-alpha.12` is on Maven Central; until then keep `0.2.0-alpha.11`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.12` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- Code that catches the failures of a kernel client catches `OutgoingCallFailure` (`import com.eolentislabs.eolent.kernel.outgoing.OutgoingCallFailure`) and checks its `kind`: see the note below.
- An `-application` project that depends on `eolent-kernel-http`: move the call behind a client interface that the infrastructure implements. A new application's build refuses that dependency (`eolentLayers`, run by `check`); an application made earlier gets the check by copying the block of a new application's `build.gradle.kts`.
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.12 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.12`, then `npm install` and its tests. A list gets _Export to Excel_ without a change.

**Breaking for code that catches the failures of a kernel client** (hub plan `client-of-an-outside-service`, decision 4). A client of `EolentHttpClients` now throws one type, `OutgoingCallFailure`, with a `kind` (`OutgoingCallFailureKind`): `NotConfigured`, `CircuitOpen`, `NoAnswer` or `Refused`. Both are imported from `com.eolentislabs.eolent.kernel.outgoing`: they live in the core kernel (`eolent-kernel`, hub plan `collection-actions-and-failure-kinds`, decision 4), so a use case in the application layer can catch them without `eolent-kernel-http`. **Breaking for an application whose application layer depends on `eolent-kernel-http`:** a generated application's `check` now fails on it (task `eolentLayers`, decision 6); move the call behind a client interface in infrastructure (an application made earlier gets the check by copying the `eolentLayers` block of a new application's `build.gradle.kts`). It replaces the `PlatformException` (`503 Eolent.Unavailable`) these calls threw, and the `HttpClientErrorException`, `HttpServerErrorException` and `ResourceAccessException` of Spring's `RestClient`, which no longer reach the caller of `retrieve()`. A catch site that names them changes to the kernel's type and switches on the kind:

```kotlin
// before
catch (e: PlatformException) { ... }           // or HttpClientErrorException, RestClientResponseException, ResourceAccessException

// after
catch (e: OutgoingCallFailure) {
    when (e.kind) {
        OutgoingCallFailureKind.NotConfigured -> ... // nothing was sent: a setting is missing or wrong
        OutgoingCallFailureKind.CircuitOpen -> ...   // nothing was sent: try again after the break
        OutgoingCallFailureKind.NoAnswer -> ...      // the other side may have done the work
        OutgoingCallFailureKind.Refused -> ...       // e.status, e.responseBody
    }
}
```

`OutgoingCallFailure` is an `EolentException` of the type `503 Eolent.Unavailable`, so an operation that lets it pass answers as before, and a catch of `EolentException` still catches it; the library's exception stays its `cause`, so a log or a test that reads it keeps its detail. Two answers change: the last `5xx` after the retries is now an answer (`exchange()` and a request's own `onStatus` get it; `retrieve()` throws `Refused` with its status and body, where it threw `503` with no status), and a redirect is `Refused` for `retrieve()`. A request's own `onStatus` still wins over the kernel's handler. The caller's own cancellation (an interrupted thread) is not a kind: it stays what the interruption raised. A client made by `eolent client add` keeps working; its generated test asserted `PlatformException` for a `503` answer: assert `OutgoingCallFailure` with the kind `Refused` (new clients are generated so).

- **Fixed: a breaker that opens between retries no longer hides a sent attempt** (`eolent-kernel-http`). When an attempt's `5xx` or timeout opened the circuit, the next attempt was refused and the call ended as `CircuitOpen`, which says nothing was sent. Now only a refused first attempt is `CircuitOpen`; a refused later attempt ends the call with the outcome of the attempt before: its `5xx` answer (`Refused` with its status and body for `retrieve()`, the answer for `exchange()`), or `NoAnswer`. The kept answer is read into memory (at most 1 MiB of its body; a longer body is cut and keeps the answer's own `Content-Length`, so a reader sees it is incomplete) and its connection released before the wait for the next attempt. The failure kinds are new in this release (the Breaking entry above), so no released version ended a retried call as `CircuitOpen`; code written against this release's kinds should expect `CircuitOpen` only when nothing was sent.
- **Added: outgoing failures have four kinds** (thrown by `eolent-kernel-http`, the types in `eolent-kernel`; see the note above and `docs/integrations.md`): `OutgoingCallFailure` with `kind`, `client`, `status` and `responseBody` (the start of the body, at most 16 K characters, never in the message), and `OutgoingResponses.ensureSuccessOrThrow(response, request)` for `exchange()`. A client with no base address, or whose base-address setting holds no absolute address, now fails as `NotConfigured` before anything is sent. A connection lost while the body is read is `NoAnswer` too. The webhooks module records a failed delivery by its kind, and a receiver's `5xx` by its status.
- **Added: optional and conditional headers of an outgoing client** (`docs/integrations.md`). `OutgoingCallOptions.optionalHeaderSettings` works like `headerSettings` but sends the header empty when its setting has no value, instead of stopping the call; `conditionalHeaders` (`ConditionalHeader("Octo-Env", "test", "Booking.Octo.TestMode")`) sends a fixed header while a `boolean` setting is true. Both are read per request, in the tenant context of the call. **Breaking:** a header named twice across the header options (`headers`, `headerSettings`, `optionalHeaderSettings`, `conditionalHeaders`) is now refused when the client is created, so such an application stops at startup; before, the fixed header won and the setting was ignored. Remove the duplicate: keep the option you mean.
- **Documented: a call between two commits** (`docs/integrations.md`). The application layer repeats each commit after a lost version race through `UnitOfWork.runRetryingConflicts`, the port it already has (the conflict helper of the plan's decision 9; nothing new to inject), and never repeats the outside call.
- **Added: `docs/module-manifest.md`** (also in `search_docs` as `eolent-docs/module-manifest.md`, and named in a new module's `AGENTS.md`): the manifest's `errors` and `localization` blocks with an example (a `409` with an argument), the setting value types and the Kotlin type each is read as, and how to keep an outside service's local date-time with its offset.
- **Added: `search_docs` indexes the manifest's JSON schema** (the copy this version checks `module.json` against): `eolent-docs/schema/module.schema.md`, one section per definition (`setting`, `error`, `localization` ...) with its properties and its JSON.
- **Added: a generated list takes `filter[id]`** (`eolent module add`, `eolent entity add`): ids separated by commas answer the rows of the tenant that have one of them. It lets a client read the names of many linked records in one call. An entity made earlier keeps working; to add it, put `ListFilter("id", ListFilterType.UUID)` into its `@EolentList`, `ids: List<UUID> = emptyList()` into its query, `ids = request.equal["id"].orEmpty().map { it as UUID }` where its controller makes that query, and `r.id in :ids` into its store's `where` when `ids` is not empty.
- **Added: a mirror of an outside service** (hub plan `client-of-an-outside-service`, decision 1). `eolent entity add` (and `module add`, tool `add_entity`) takes `--key <field>`, the natural key the other side names a row by, and `--key-within <field>` for a child whose key is unique within its parent: the table gets a unique index on (tenant, [parent,] key) and the store `findByKey` and `remove`; the generated test checks both and that a second row with the key is refused. A field option `server` (or `--server <field>`) marks a field only the module writes (a status, the other side's reference, the last error): it is in the answer and in no request, reading of a body, sample body or web definition, and a new row starts at its default. With `--no-create --no-update` the entity is a mirror, and the module's `AGENTS.md` says so in its generated block.
- **Added: `eolent action add <Module> <Entity> <verb>`** (tool `add_action`, decision 2): `POST /api/v1/<plural>/{id}/actions/<verb>` with an optional request (`--request note:string:200,force:bool:required`) and an answer that is the entity with its ETag or a record of its own (`--response RefreshResult`); the permission `<Module>.<Plural>.<Verb>` goes right after the entity's own, the operation into the manifest, the use case `<Entity><Verb>Action` is written to fill in, and a test runs it with and without the permission (and from another tenant in a `multi` application).
- **Changed: the job `eolent job add` writes is a loop over items** (decision 3): it checks for a cancel before each item, goes on past a failed item and fails the run at the end with the first failure (the others suppressed). Its test builds the `JobContext` with a helper that names each argument. The next steps name `POST /api/v1/jobs/<name>/actions/run` with `Idempotency-Key` and `GET /api/v1/job-runs/{jobRunId}` (host jobs: `host-jobs`, `host-job-runs`). `job add` puts the jobs module back into the host's build and catalog if an application lost it (`eolent new` installs it).
- **Added: a development administrator of the deployment** (decision 6). A `multi` application made by `eolent new` seeds a host operator with the host administrator role (`eolent.identity.host-seed[0]`, `DevTokens.HOST_ADMINISTRATOR`) and prints `DEV HOST TOKEN` beside `DEV TOKEN`; `README.md` and `AGENTS.md` say how to set a module's settings with them, and the generated `ApplicationTest` reads the settings (and the host settings) with them. An application made earlier: add the three `eolent.identity.host-seed[0]` lines of a new application's `application-dev.properties`.
- **Fixed: a generated application with many test classes ran out of database connections** (`FATAL: sorry, too many clients already` on PostgreSQL). Each test class has a Spring context of its own with a pool of its own; the generated `ApplicationTest` now starts the test database with `max_connections` 1000 and gives each context a pool of 5. An application made earlier: add `.withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=1000")` (MySQL: `.withCommand("--max-connections=1000")`) to its container and `registry.add("spring.datasource.hikari.maximum-pool-size") { 5 }` to `database(registry)`.
- **Added: `Memory<Entity>Store`** (decision 9): every entity gets the store as a list in memory in the application's test sources, one shared fake for the tests of its use cases; a query added to the store goes there once.
- **Changed: a module's `AGENTS.md` is a short generated block and the module's own text** (decision 10). The block, between `<!-- eolent:generated ... -->` and `<!-- eolent:end -->` (at most 2 KiB), says where things are and what the command line added (a mirror); the reference (layout, how to add things, the rules that are easy to break) moved to `modules/<module>/docs/agents/module-guide.md`, which `llms.txt` links and `get_module_guide` returns. A module made earlier keeps its guide; `entity add` reports the line to add by hand when the block is missing.
- **Changed: the tools contract is the hub's at eolent/eolent#169** (`hub-ref.txt`): `add_action`, `add_entity`'s `key` and `keyWithin`, the field option `server`, and the descriptions of `add_job` and `get_module_guide`.
- **Added: the tool `add_module` takes `noCreate` and `noUpdate`** (hub tools contract, eolent/eolent#167), as `module add --no-create --no-update` already did on the command line: a module's first entity without the native create or update, such as a mirror that a sync writes. Found by the OCTO client's agent spike.

## 0.2.0-alpha.11

The kernel authenticates an application's outgoing calls (API key header, bearer token, basic), with the credential read per request from the tenant's settings and sent only to the client's own base address; a web project tells an open page that a new version was deployed. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.11`; the command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.11`.

**Upgrade from `0.2.0-alpha.10`** (once `0.2.0-alpha.11` is on Maven Central; until then keep `0.2.0-alpha.10`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.11` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- A client made by `eolent client add --auth key` before this release keeps working: it adds its header itself. To let the kernel do it (per tenant, only to the base address), set `authentication` in its options; `docs/integrations.md` shows how.
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.11 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.11`, then `npm install` and its tests. A proxy or CDN of your own in front of the site must pass the `Cache-Control` of `index.html` and `version.json` (see below).

- **Added: the kernel authenticates outgoing calls** (hub plan `outgoing-client-auth`). `OutgoingCallOptions.authentication` (`OutgoingAuthentication.ApiKeyHeader`, `Bearer`, `Basic`), `headers` and `headerSettings`: the settings are read per request in the tenant context of the call, the credential goes only to the base address's origin (and with `require-https` only over `https`), a missing setting stops the call with `503 Eolent.Unavailable`, and a header the request sets itself wins. `eolent client add --auth` (tool `add_client`) takes `bearer` and `basic` besides `key`, and the generated client no longer adds the header: it sets the option. A client made earlier keeps working; `docs/integrations.md` shows the move.
- **Added: a notice that a new version of the web project was deployed** (hub plan `new-version-prompt`). It comes with the kit at the same version: the shell's `versionCheck` and the web template's build id, `version.json` and cache headers. A proxy or CDN of your own in front of the site must pass `Cache-Control` of `index.html` and `version.json` as it is or revalidate them, and never cache them; `eolent-web upgrade` moves the four template files you have not edited (`Caddyfile`, `vite.config.ts`, `src/App.tsx`, `src/vite-env.d.ts`) and lists the others. See "Upgrade and roll back" of `DEPLOYMENT.md`.

## 0.2.0-alpha.10

The fixed tenant is removed, a host is ready only when it has finished starting, and the web projects get the standard list and record screens. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.10`. The command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.10`: the screens of the platform modules and the ones `entity add --ui` writes have one layout, a list page and an open record that is text until _Edit_.

- **Fixed: `/health/ready` no longer answers ready before the host has finished starting.** Spring Boot runs the start-up runners (the identity seed and the first administrators, the tenants seed, the start of the jobs) after the web server already listens, so a host could answer `200` on `/health/ready` while the users of its seed did not exist yet. A request in that window got a `403` for a principal that was about to be created, and an orchestrator could send traffic to a host that was not done. The platform now registers a readiness check on Spring's readiness state: `503` with the reason `not_ready` until every runner has returned, and again once the host starts to shut down. Nothing to do in an application; a check that polls `/health/ready` simply waits a little longer.
- **Fixed: the deployment kit's `Caddyfile` no longer compresses `/api/*`.** Caddy changes the ETag of a response it compresses (`"…-gzip"`), and the host refused that tag when a client sent it back in `If-Match` (412), so no record could be changed through the proxy. Applications generated earlier: in `deploy/Caddyfile`, replace `encode zstd gzip` with `@compress not path /api/*` and `encode @compress zstd gzip`; a web project's `web/Caddyfile` gets the same fix from `@eolent/web`.
- **Removed: the fixed tenant** (hub plan `remove-fixed-tenant`, step F2). `eolent.tenancy.fixed-tenant-id`, `TenancyOptions.fixedTenantId`, `TenancyOptions.onlyTenantId`, the `fixedTenantId` of `JobTargets` (now `builtInTenantId`) and of `TenantSeeds.ensureAll` (now `builtInTenantId`) are gone, and a deployment that still sets the property stops at start-up with an error. Migration: replace `eolent.tenancy.fixed-tenant-id` with `eolent.tenancy.mode=single` plus `eolent.tenancy.built-in-tenant-id`, or with `multi` and no fixed tenant if the deployment really has several tenants. The start-up error is dropped one release later.

**Upgrade from `0.2.0-alpha.9`** (once `0.2.0-alpha.10` is on Maven Central; until then keep `0.2.0-alpha.9`):
- A deployment that still sets `eolent.tenancy.fixed-tenant-id` stops at start-up: replace it first (see "Removed" above).
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.10` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- `deploy/Caddyfile`: stop compressing `/api/*` (see "Fixed" above).
- A web project: `npx --yes --package @eolent/web@0.2.0-alpha.10 eolent-web upgrade --web web --eolent-version 0.2.0-alpha.10`, with `--name`, `--auth` and `--api-url` for a project made before this release, then `npm install` and its tests. It moves the `@eolent/*` versions and the template's files, and lists the files that you edited. Your own screens, the generated ones too, stay as they are and keep working. A variable typed `ToastTone` that is passed to `notify` of `useToast` is typed `NoticeTone` now.

## 0.2.0-alpha.9

Single-mode conformance and the move from `single` to `multi`, with fixes to the webhooks store and to what the generators write. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.9` (one version for all of Eolent, hub ADR 0024). The mail module of that release is a .NET module; there is no mail module in the Kotlin artifacts yet. The command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.9`.

- **Added: a start-up warning when the tenants seed does not match the data** (follow-up of K-S5). A `multi` host whose database holds rows under a tenant id that no tenant of the tenants module has (after a move from `single`, the former built-in tenant, when `eolent.tenants.seed[n].id` is not that id and an empty second tenant was created) logs a WARN naming the id the data uses; it does not stop. `TenantDataCheck` (tenants infrastructure) looks at every table with a `tenant_id` column, ignoring the nil UUID of host rows. The generated `DEPLOYMENT.md` of a `single` application points to the warning.
- **Added: the conformance sample and generated applications run in `single` mode** (step K-S4 of `docs/plans/single-mode-tenancy.md`). The sample host (`samples/conformance-host`, not published) has a profile `single`: the hub's tenant "a" as the built-in tenant, no tenants module, no host principals, tokens without `tenant_id` and the tokens of the single-mode category (`EOLENT_TOKEN_NO_TENANT_CLAIM`, `EOLENT_TOKEN_OTHER_TENANT_CLAIM`), with `conformance-fixtures-single.json`. CI runs the hub's suite on it (PostgreSQL 18 and MySQL 9.7), and the conformance job of a generated application runs on a `single` application on both databases and on a `multi` one on PostgreSQL. Nothing in the published artifacts changes.
- **Added: the procedure from `single` to `multi`** (step K-S5 of `docs/plans/single-mode-tenancy.md`). The generated `DEPLOYMENT.md` of a `single` application has the section "From one organisation to many tenants (single to multi)": the tenant claim at the identity provider first, then one change of code and configuration (the tenants module, `eolent.tenancy.mode=multi`, no built-in tenant settings, `eolent.tenants.seed` with the built-in tenant's id, slug and name and no administrator address), migration, restart. Going back to `single` is not supported. `SingleToMultiTest` runs the move on one database, on PostgreSQL and MySQL, for what the identity module keeps. The templates of `eolent new` change (the section and the link, for new `single` applications); the platform artifacts do not: `eolent.tenants.seed[n].id` already existed.
- **Fixed: the webhooks store loses no end of an attempt** to a deadlock (release by key, a deadlock victim is repeated), to a late end (the end is bound to the attempt's start) or to a mark that cannot be cleared after a committed end.
- **Fixed: the OpenAPI document** no longer lists a nullable property that is left out when null, or has a default, as required; the Kotlin type `NON_NULL` is also read from the constructor parameter.
- **Fixed: `entity add`** uses a referenced entity's own decimal precision and scale in the generated test.
- **Fixed: the development database's port** comes from `DB_PORT` and listens on loopback only.

**Upgrade from `0.2.0-alpha.8`** (once `0.2.0-alpha.9` is on Maven Central; until then keep `0.2.0-alpha.8`):
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.9` and the SHA-256 of the published `eolent-cli` jar, which the release run's `stage` job prints).
- A web project: raise the `@eolent/*` versions in `web/package.json` to `0.2.0-alpha.9`, then `npm install`.

## 0.2.0-alpha.8

Secrets of records, the `single` tenancy mode, lookups through MCP and the fixes below. This release is on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.8` (one version for all of Eolent, hub ADR 0024); the line's release is made for a security advisory in the .NET stack's `Microsoft.Bcl.Cryptography` dependency, which the Kotlin artifacts do not use, so nothing in this list fixes a vulnerability (the per-row protection of webhook signing secrets is a hardening, not a fix for a known exposure). The command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.8`.

- **Added: the report of the mapping**, `GET /api/v1/group-mapping` (`identityGroupMappingGet`, host permission `Identity.GroupMapping.Read`;
  hub `spec/permissions.md` section 2, Checking the mapping). It shows what tokens carried over the last 90 days: when each mapped group
  was last seen with how many users and operators hold its role from the mapping (and how many tenants have no role of that name), the
  groups that tokens carried and no row maps (at most 200), the tokens without the groups claim, and, where grants come from an external
  source, when the permission service last allowed each row of the mapping. A background thread records the sightings (a bounded queue, at
  most one write per name per five minutes per instance, so a count is a lower bound; a group name and a count, never a person, tenant or
  token). **Upgrading:** the migration `V7__group_sightings` adds the table `eolent_identity_group_sighting`; the identity module runs it with
  its other migrations.
- **Added: lookups through MCP.** `add_module` and `add_entity` of `eolent mcp` take `lookup` and `rows` (`{ code, name? }`
  in their order), as `--lookup` and `--row Code=Name` on the command line; before, the Kotlin server refused them. `rows`
  without `lookup: true`, and a lookup with `fields`, are refused before anything is written.
- **Added: `--field <name>:secret[:required]`** on `eolent entity add` and `module add` (and the type `secret` in the MCP
  tools): a secret of the record, protected in its column, written and never read back (`<name>IsSet`), redacted in the
  audit log, with a generated test. `--ui` is refused for such an entity until the web screens have a write-only input.
- **Added: the `single` tenancy mode in the kernel** (hub ADR 0017, step K-S1 of `docs/plans/single-mode-tenancy.md`). `eolent.tenancy.mode=single` with `built-in-tenant-id` runs every request in one built-in tenant, without host principals or host-only operations; the default stays `multi`. `TenancyOptions` has new properties, and `EolentClaims.callerOf` and `JwtBearerAuthenticator` now require the deployment's `TenancyOptions` (`callerOf(claims, tenancy)`, `JwtBearerAuthenticator(decoder, tenancy, mapping)`), so no caller is read in the wrong mode.
- **Added: the identity module in `single` mode** (step K-S2). The `tenants` dependency of the identity module is optional (hub ADR 0023). In `single`, a token with no tenant claim signs in to the built-in tenant, `eolent.identity.bootstrap.tenant-administrators` invites the first administrators once, and the host operator settings are refused.
- **Added: secrets of records** (hub ADR 0026, `spec/settings.md` section 2a, [docs/secrets.md](docs/secrets.md)): `SecretPurposes.record`, `SecretColumn` and `RecordSecrets` for a secret per row of a module's data. The re-encryption jobs of the settings module now also rewrite declared columns.
- **Changed: the webhook signing secrets are protected per row** instead of under one purpose. Existing rows are read as before and rewritten by `Webhooks.Secrets.Reencrypt` (daily, where the jobs module runs); the host warns after its start while a row is still on the old purpose. A later release removes the old purpose: do not upgrade to it while the warning appears. **Upgrade every instance together:** an instance of the previous release cannot read a secret this one has written, so a delivery it makes of such a subscription fails and is retried.
- **Breaking, for code that uses the webhooks classes directly:** `WebhookService` and `WebhookDispatcher` take `RecordSecrets` instead of `SecretProtector`, `WebhookService.PURPOSE` is gone, and `WebhookStore` has `updateSecrets` and `dropEndedSecrets` instead of `allSubscriptions` and `replaceSecrets`; `update` no longer writes the secrets.
- **Changed: `eolent new` makes a `single` application by default** (step K-S3). `eolent new <Name> [--tenancy single|multi]`: a `single` application has the built-in tenant (`eolent.tenancy.mode=single` and a built-in tenant id derived from its name and package), no tenants module, a development seed of one administrator and a user with no role, a DEV TOKEN with no `tenant_id`, `EOLENT_IDENTITY_BOOTSTRAP_TENANT_ADMINISTRATORS_0` in `deploy/.env.example`, and a restore drill that looks for the administrator role instead of a tenant. `--tenancy multi` is what `eolent new` made before. `eolent.json` records the mode (`tenancy`; an application without it is `multi`), `module add` and `entity add` write a `single` application's API tests without the test of another tenant, and the MCP tool `new_application` takes `tenancy` and always passes the mode on: a call without it now makes a `single` application, where it made a `multi` one. `OwnTokenIssuer.issue` has a `tenantClaim` parameter for a token without `tenant_id`.
- **Added: a Kotlin implementation of the Parties add-on module**, in its own repository, [eolent-parties-kotlin](https://github.com/eolent/eolent-parties-kotlin)
  (plan: `docs/plans/parties-kotlin.md`). It builds on the released artifacts of this repository and is not released yet.
- **Changed: the generated application's `README.md` and `AGENTS.md`, and `docs/getting-started.md`,** run `./gradlew` on the JDK 25 that
  `java eolent/Eolent.java java-home` prints (given as `JAVA_HOME`), so they work with another default Java. When `java-home` fails, do not run
  `./gradlew` with another Java.
- **Added: allowed private networks for outgoing calls** (hub ADR 0025). The operator lists, per client, the private networks it may reach (`eolent.outgoing-addresses.clients.<name>.allowed-networks`), instead of turning the address check off; loopback, link-local, unspecified, multicast and cloud metadata addresses stay refused, and the webhooks module takes no list. New: `OutgoingCallOptions.allowedNetworks` and `OutgoingAddressPolicy.forClient`. `OutgoingAddressProperties` and the constructor of `OutgoingAddressPolicy` gained a parameter: code that passed `dns` by position names it now.
- **Fixed: an empty or `null` id in a list answers `400`, not `500`.** `POST /api/v1/users` with `"roleIds": [""]`, and
  a `null` permission or webhook event type, are `400 Eolent.Validation` with `Eolent.Validation.Invalid` at the value
  (`/roleIds/0`).
- **Changed: a body value of the wrong type is `Eolent.Validation.Invalid` with a pointer**, not
  `Eolent.Validation.Malformed` without one. `Malformed` stays for a body that cannot be parsed.
- **Changed: an unknown role id in an invitation** is reported at its place (`/roleIds/<index>`), not at `/roleIds`.

**Upgrade from `0.2.0-alpha.7`:**
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.8` and the SHA-256 of the published `eolent-cli` jar; the release run's `stage` job prints that hash, and a follow-up PR after the release puts it in the getting-started page and in the Eolent plugin's launcher).
- Upgrade every instance of an application that uses the webhooks module together (see the signing secrets entry above). The webhooks classes changed as listed there.
- `OutgoingAddressProperties` and the constructor of `OutgoingAddressPolicy` gained a parameter: code that passed `dns` by position names it now. `EolentClaims.callerOf` and `JwtBearerAuthenticator` take the deployment's `TenancyOptions`.
- A web project: raise the `@eolent/*` versions in `web/package.json` to `0.2.0-alpha.8`, then `npm install`.

## 0.2.0-alpha.7

The integration pieces (hub ADRs 0019 to 0022, plan `docs/plans/integrations-i4.md`): background jobs with schedules and working-day calendars, tenant and host settings with secrets, outgoing calls, webhooks and an incoming-webhook helper, each with its generator command. Fifteen new artifacts (42 in all): the jobs, settings and webhooks modules with their layers, `eolent-kernel-jobs` and `eolent-kernel-http`. Released on the shared version line with eolent-dotnet and eolent-react `0.2.0-alpha.7`; the command line's web projects use `@eolent/web` and the `@eolent/*` kit `0.2.0-alpha.7` (the jobs, settings and webhooks screens, the proxy sign-in and entity definition version 2).

- **Added: background jobs** (#81, #82, #83; hub ADR 0019, `spec/jobs.md`). A module declares `jobs` in its manifest (cron, IANA zone, calendars, durations); `JobScheduler` claims an occurrence with a unique insert, retries with backoff, times out, takes over a stalled heartbeat and skips an overlap; the jobs module stores the runs per vendor and serves the operations of `spec/jobs.md` section 5 with holidays, failure events and audited run, pause and resume. The claim holds on PostgreSQL and MySQL (`JobsContractTest`, two scheduler instances, one stopped mid-attempt).
- **Added: secret settings and the settings module** (#84, #85). A setting of `valueType` secret is encrypted with AES-256-GCM and a key ring (`eolent.secrets.keys-path`, `current-key`, `inline-keys`), the key id stored in each value; the settings module serves tenant and host settings and never returns a secret. The deployment kit keeps the key ring (`deploy/keys`, `new-key.sh`), `backup.sh` copies it to `KEY_BACKUP_DIR` (refused without one) and `restore.sh --keys-from` restores it; the template installs the jobs and settings modules with a development key.
- **Added: outgoing calls** (#86, `eolent-kernel-http`, hub ADR 0022, `docs/integrations.md`). `EolentHttpClients` makes a `RestClient` per outside service on Apache HttpClient 5: timeouts per attempt and in total, retries only for safe or `RETRYABLE`-marked calls, a circuit breaker, no redirects, one span and one log line per attempt without query, headers or body, `503 Eolent.Unavailable` when the service cannot answer. A checked-address mode refuses private, loopback and link-local targets (`eolent.outgoing-addresses.exempt` lets a test deployment's receiver through; a production profile refuses to start with one).
- **Added: webhooks** (#87, #88; hub ADR 0021, `spec/events.md` sections 9 and 10). `IncomingWebhookEndpoint` beans served in the order of section 10 (body limit, tenant from the endpoint, Standard Webhooks or HMAC on the raw bytes with a secret setting, the sender's event id claimed for 7 days); the webhooks module has tenant and host subscriptions, the secret shown once and stored with the key ring, rotation with an overlap (both signatures), a dispatcher with its own table and delivery statuses `pending`, `delivering`, `succeeded` and `failed`, and resend.
- **Added: `eolent job add` and `eolent client add`** (#89, with the MCP tools). `job add` writes the job class, its registration, the manifest entry with a run permission and a test; `client add` writes a client in three layers on `EolentHttpClients`, its base-address and API-key settings and a test against recorded answers.
- **Added: `eolent web add --auth proxy`** (#74): a web project for an application behind your own proxy that signs people in and adds the token (hub ADR 0016); it needs `@eolent/web` `0.2.0-alpha.7`.
- **Conformance** (#90): the hub's categories for jobs, settings, webhooks and incoming webhooks pass on PostgreSQL and MySQL; the tools contract and the MCP inputs follow eolent/eolent#121. The platform comparison with the React kit's description now covers these modules too (#94): a subscription read has no `secret`, creation and rotation answer with a required one, the delivery list has no total, and a host job's run takes no `Idempotency-Key`.
- **Changed: JDK 25 no longer has to be your default Java** (#92). The launcher (`eolent/Eolent.java`) starts on any `java`
  from JDK 11 on and, when that is not a JDK 25, runs the command line as a child process on an installed JDK 25 it
  finds: `EOLENT_JAVA_HOME` (when set, nothing else is tried), `JAVA_HOME`, macOS's `java_home` and
  `/Library/Java/JavaVirtualMachines`, Homebrew's keg-only `openjdk@25`, SDKMAN, asdf, IntelliJ's `~/.jdks`, Gradle's
  `~/.gradle/jdks`, `/usr/lib/jvm`, and the usual folders under Program Files. `java eolent/Eolent.java java-home`
  prints the JDK it uses. With none it exits 3 and names an install command that leaves the default Java as it is
  (`brew install openjdk@25` on macOS). The command line gives its JDK to `./gradlew` as `JAVA_HOME`, so
  `migrations apply` and `web sync` work with another Java on the `PATH`. An application's copy of the launcher
  changes only when you copy the new one from an application made by this release.

**Upgrade from `0.2.0-alpha.6`:**
- Change the Eolent version of the application (`eolent` in its build, `eolentVersion` in `eolent.json`, and the launcher pin in `eolent/Eolent.java`: version `0.2.0-alpha.7` and the SHA-256 of the published `eolent-cli` jar, `2b10bdceb8605fa9c58b2c049d7554c109728fff410a060036d89bbdf26a855d`, as in the getting-started page).
- The new modules are opt-in. Adding the jobs, settings or webhooks module adds its tables (their migrations run at startup, or in the deployment kit's `migrate` service). Secret settings need the key ring to be kept: mount `deploy/keys` and set `KEY_BACKUP_DIR` for `backup.sh`; an application of your own must keep the ring too, or stored secrets cannot be read after a restart.
- A web project: raise the `@eolent/*` versions in `web/package.json` to `0.2.0-alpha.7`, add `@eolent/settings`, `@eolent/jobs` and `@eolent/webhooks`, register their screens as the template now does, then `npm install`.
- Entity definitions are `definitionVersion` 2 (see the entries below); an application made before keeps working, and its generated API tests leave out the isolation checks until you add the second tenant seeds (`entity add` says which).

Also in this release (the S2 changes):

- **Added: tenant seeds** (`TenantSeed`, `ActiveTenants`, `TenantSeeds` in `kernel.tenancy`). A module registers a
  `TenantSeed` bean: the data every tenant starts with, made by an idempotent `ensure()` that runs with the tenant
  set. At every start the seeds run in every tenant (the fixed tenant of a single-tenant deployment, else every active
  tenant the tenants module lists), after the tenants of `eolent.tenants.seed` are created. The tenants module runs
  them for a new tenant from its `tenants.tenant.created` event, with the outbox's retries. A tenant whose seeds fail at
  the start is logged and skipped (the next start tries again). A seed may run twice at once, so it checks and writes
  in one serializable unit of work, or treats a unique violation as already seeded. The start pass runs every seed in
  every tenant in turn, so it grows with the number of tenants; a seed that fails in a new tenant until the outbox
  gives up leaves that tenant to the next start.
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
- **Added: lookup entities** (`entity add Priority --module Tracker --plural Priorities --lookup --row Low --row Normal
  --row High`), for a list a tenant manages. The entity has the fields `name`, `code` and `sortOrder`, and its list
  sorts by `sortOrder`. Its definition and every reference to it carry `lookup: true`, so the web form shows a select
  of all its rows. Every tenant gets the starting rows, through the kernel's tenant seeds (made only while the
  tenant has none of its rows). A tenant that deletes every row of a lookup (one made with `--delete`) gets the
  starting rows back at the next start: an empty lookup counts as not yet seeded.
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
