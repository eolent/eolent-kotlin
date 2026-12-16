# The module manifest: errors, messages, settings and an outside service's date-times

What a module's `module.json` (in its `-api` project, at `src/main/resources/META-INF/eolent/modules/<module>/`) can declare beyond what `eolent entity add` writes. The full schema is in `search_docs` (`eolent-docs/schema/module.schema.md`, one section per definition: `error`, `localization`, `setting` ...); the rules are the hub's `spec/localization.md` and `spec/settings.md`.

## An error of the module, with its message

A refusal that a client must tell apart from others (a booking that is confirmed already, a name that is taken) is a code of the module, declared in `errors`, with a message in the module's resource files. Here a `409` with one argument:

```json
"errors": [
  {
    "code": "Booking.Bookings.AlreadyConfirmed",
    "status": 409,
    "description": "The booking was confirmed before.",
    "arguments": [ "reference" ]
  }
],
"localization": {
  "defaultCulture": "en",
  "resources": [ "i18n/en.json", "i18n/cs.json" ]
}
```

`i18n/en.json` beside `module.json` (so in the jar at `META-INF/eolent/modules/<module>/i18n/en.json`), and `cs.json` with the same keys, or fewer:

```json
{
  "Booking.Bookings.AlreadyConfirmed.Title": "The booking is confirmed already",
  "Booking.Bookings.AlreadyConfirmed.Detail": "The booking {reference} was confirmed before; it cannot be confirmed again."
}
```

The use case declares the type once and throws it with the argument's value:

```kotlin
val ALREADY_CONFIRMED: ErrorType = ErrorType(ErrorCode.module("Booking", "Bookings", "AlreadyConfirmed"), 409)

throw ModuleException(ALREADY_CONFIRMED, "The booking was confirmed before.", mapOf("reference" to booking.reference))
```

The answer is a problem details body with the code, the `title` and `detail` in the caller's language, and `reference` as a property of its own, so a client can show its own text. The second argument of `ModuleException` is English text for the log; it is never shown.

- The code starts with the module's PascalCase name; every key of a resource file does too.
- `ModuleException` is for `409` and `422`; a missing row is `NotFoundException`, an invalid input `ValidationException`.
- Every code in `errors` needs its `.Title` in the file of `defaultCulture`; `.Detail` is optional. A key in another culture's file must also be in the default one.
- A `.Detail` uses only the arguments its code lists in `arguments` (names in camelCase).
- The host checks all of this when it starts and does not start while a rule is broken; the message names the module and the key.

## Setting value types and how they are read

`Settings` (`eolent-kernel`) reads a declared setting with the method of its type; reading it as another type fails. Without a value at any level the manifest's `default` applies, then the type's default.

| `valueType` | Read with | Kotlin type | Without a value or default |
| --- | --- | --- | --- |
| `boolean` | `settings.boolean(name)` | `Boolean` | `false` |
| `integer` | `settings.long(name)` | `Long` | `0` |
| `number` | `settings.number(name)` | `BigDecimal` | `0` |
| `string` | `settings.string(name)` | `String` | `""` |
| `secret` | `settings.secret(name)` | `String?`, decrypted; scope `global` or `tenant`, no `default`; the API never returns it | `null` |

`settings.value(name)` gives the value as a `ManifestValue` of the setting's type. There is no date or decimal-with-scale setting type: keep such a value in a `string` and parse it where it is read. A setting that turns a header of an outside call on is a `boolean` (`conditionalHeaders` of `OutgoingCallOptions`, see `integrations.md`).

## A date-time of an outside service, with its offset

A supplier often sends the local time of a place with its offset (`2026-12-20T09:00:00+01:00`, the start of a tour). A `datetime` field (`Instant`) keeps the instant, not the offset (both databases store it in UTC), so the local time the supplier showed is lost. Keep it as the supplier sent it, and a date beside it for filtering:

```bash
java eolent/Eolent.java entity add Availability --module Booking --field 'startsAt:string:required' --field 'startDate:date:required'
```

- `startsAt` is the text as sent (ISO 8601 with its offset). Values of one place sort as written; do not compare the texts of two places with different offsets.
- `startDate` is the local date of that text (`2026-12-20`, a `LocalDate`), written by the code that stores `startsAt`; lists filter and sort by it.
- Parse the text with `OffsetDateTime.parse(startsAt)` where an instant is needed (to compare with now, to schedule a job).
