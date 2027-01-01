# Texts of a record in several languages

The contract is the hub's `spec/content-languages.md` (ADR 0054). The plain property always holds the main language; other languages are stored apart, in the kernel's table `eolent_translation`.

## Turning it on

1. In the module's manifest, depend on `localization` and list the properties: `"translatedProperties": ["name", "description"]`. Never a secret or sensitive one.
2. Declare a bean, which the kernel checks against the manifest at startup:

```kotlin
@Bean
fun productTranslations() =
    TranslatedRecords("Catalog.Product", ProductRow::class.java, mapOf("name" to 200, "description" to 4000)) {
        (it as ProductRow).id
    }
```

The tenant chooses the languages with the setting `Localization.ContentLanguages`, the main one first, for example `cs,en,de`.

## In the operations

The operations of the module find the record as they always do (tenant, record access, soft delete) and then call `ContentTranslations`, inside their unit of work:

| Operation | Call |
|---|---|
| create | `apply(entity, id, body)`; add its changes to the audit entry |
| update (merge patch) | the same; when it answers a change, give the record a new version and publish the update event |
| replace (`PUT`) | `apply(entity, id, body, TranslationWrite.REPLACE)` |
| read of one, and the answers of the writes | `read` for `translations`; with `ContentLanguageParameter.read(request)`, `localize` for `localized` |
| list | `localize` for the page; `matching` for `q` |

A list declares `translated = true` in `@EolentList`, a read of one `@EolentContentLanguage`.

The texts of a record are removed with it in the same unit of work (a hard delete or a purge); a soft delete keeps them.

## Imported entities

The other application's table holds no version of the translations: add `versionPart(entity, id)` to the parts of the record's version.

## Not included

A load writes the main language only. Screens are the module's own.
