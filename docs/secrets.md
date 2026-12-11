# Secrets in an application

| The secret | Where it lives |
|---|---|
| A value the deployment needs to start (database password, identity provider keys) | environment variables or the platform's secret store |
| One value per deployment or tenant, set by an operator (an outside service's API key) | a [secret setting](integrations.md): `valueType` `secret` in the manifest |
| One value **per record** (a password per source system, a token per environment) | a protected column of the module's table, below |

The contract is `spec/settings.md` sections 2 and 2a of the hub (ADRs 0020 and 0026). The key ring (`eolent.secrets.*`) is described in [configuration](configuration.md).

## A secret per record

For a new entity the generator writes all of the steps below: `eolent entity add Source --module Billing --field name:string:required --field password:secret:required`.

The webhooks module is the working example (`WebhookSecrets`, `WebhookService`, `WebhookDispatcher`).

### 1. The column

A text column of the module's table, in the migration of each vendor. The protected text is much longer than the secret (a 44 character secret becomes about 150 characters): allow `4/3 × (UTF-8 bytes + 28) + 70` and round up. The record's id is a UUID (`uuid` on PostgreSQL, `binary(16)` on MySQL).

Give the property a name that ends in `Password`, `Secret`, `Token`, `ApiKey` or `PrivateKey`, **and** list it in the entity's `sensitiveProperties` in `module.json` (camelCase, as in the API):

```json
{ "name": "Source", "tenancy": "tenantScoped", "auditing": true, "sensitiveProperties": ["password"] }
```

The audit log then records a change of it as `redacted`.

### 2. Declare the column

In the module's `-api` or `-infrastructure` layer, as a bean of the auto-configuration:

```kotlin
public val SOURCE_PASSWORD: SecretColumn =
    SecretColumn(
        module = "billing",
        entity = "Source",
        property = "password",
        table = "billing_source",
        column = "password_protected",
        tenantColumn = "tenant_id", // none: the rows are the host's
    )

@Bean
public fun billingSourcePassword(): SecretColumn = SOURCE_PASSWORD
```

The bean registers the module's secret storage, so a host under a `production` or `prod` profile does not start without a key ring, and the column for re-encryption.

### 3. Write and read through `RecordSecrets`

```kotlin
source.passwordProtected = secrets.protect(SOURCE_PASSWORD, source.id, password)
// ...
val password = secrets.reveal(SOURCE_PASSWORD, source.id, source.passwordProtected) // null when it cannot be read
```

The purpose names the module, the entity, the property and the record's id, so a protected text copied to another row or column cannot be read there. Moving a value between columns therefore means revealing it and protecting it again. `reveal` returns null and logs the row's id and the property when the key is gone or the text is damaged; answer that as "set it again".

**An update must not write the secret unless it sets it.** The re-encryption job rewrites the column without changing the row's version (the value did not change), so a store that writes every column could put the old protected text back. A JPA entity with a secret column carries `@DynamicUpdate`; a JDBC store has a statement of its own for the secret.

### 4. The API

- The value is accepted on a write (`400 Eolent.Validation` when empty) and **never returned**: not by a read, a list, a search or an export. A read shows `isSet` or the time it was set.
- Never put it into an event's `data`, a log, a trace or an exception message.
- Deleting the row deletes the secret. A copy or clone of a row leaves it unset.

### 5. Rotating the key ring

Install the settings module and the jobs module. `Settings.Secrets.Reencrypt` (each active tenant, the columns with a tenant column) and `Settings.HostSecrets.Reencrypt` (the other columns) rewrite every declared column after the settings, so an old key can be removed once no value uses it. A value that cannot be read is left and logged with its id.

The key ring is the single point of failure: back it up with the database (see the deployment kit), kept apart from the dumps.

### Moving an existing column

Give the column the purposes it was written under, as `legacyPurposes`. Values are read under the record purpose first and then under each of those; the jobs rewrite what only a legacy purpose reads, and the host warns after its start while any row (of any tenant) is on one. While a legacy purpose exists, a legacy text copied between rows still decrypts. Remove it in a later release, and only after the warning is gone everywhere; the release notes must say so, because a row still on it then is unreadable. A suspended tenant's rows are rewritten only after it is active again.

The check costs something: while a column lists a legacy purpose, every start of every instance reads and decrypts all its rows, in the background and in pages of 200, also when none is left on it (only decrypting tells which purpose a value is on). Removing the legacy purpose ends it.

### Tests to have

Round trip; a text copied to another row does not decrypt; re-encryption after a key change; the value absent from the list, the audit entry, the events and the log.
