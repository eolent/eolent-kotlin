# Import of records

An entity can have an import: `POST /api/v1/<plural>/actions/import` takes many rows, checks them or creates all of them or none (hub `spec/import.md`, ADR 0041). The command line writes it.

```bash
java eolent/Eolent.java import add Contracts --entity Contract          # an entity that exists (the MCP tool add_import)
java eolent/Eolent.java entity add Vendor --module Contracts --import   # a new one
```

`entity add` and `module add` give a new entity an import by default when it has screens (`--ui`) and a create. `--no-import` leaves it out, `--import` asks for it also without screens. An entity cannot be imported when it has no create (`--no-create`) or a required secret; asked for with `--import` that is refused with the reason, by default it is left out with a note.

It writes `<Entity>Import.kt` (the controller and the `ImportAction` bean), `<Entity>ImportQueries.kt` (the reads), `<Plural>ImportTest.kt` in the application's tests, the permission `<Module>.<Plural>.Import` and the operation in `module.json`, and says `import` in the entity's definition. A repeat changes nothing. In an application with a web project, a list screen written before the entity had an import gets its _Import from Excel_ button from `import add`, and from `web sync` (`eolent-web import`, `@eolent/web` `0.2.0-alpha.21` or later); edits of your own are kept, a screen changed where the button goes is listed for a hand change, and a screen that has the import's file is left alone. The code is read from the entity's own files, so `import add` works for an entity you have changed; what it cannot find is named and nothing is written.

## A handwritten import

`ImportReferences.department(writeAll, departmentNames)` is the reference for `departmentId`; `DepartmentNames` is a contract of the kernel (`com.eolentislabs.eolent.kernel.access`) that the identity module provides.

## The request

```json
{ "dryRun": true, "rows": [ { "number": 7, "vendor": "Acme Ltd" } ] }
```

- A row has the properties of the create request. The caller needs `Import` and `Create`.
- A linked record of the module may be named by a text in the property without `Id` (`vendor` for `vendorId`): the code or name of a lookup, else the other entity's key, else the field that names its rows. It is compared trimmed and without case, among the records the caller can see. A text that several records have is `Eolent.Validation.Ambiguous`; give the id then.
- A record owned by a department may name it by `department` instead of `departmentId`: the name of an active department, compared trimmed and without case. The caller may name their own departments, or every department of the tenant with the entity's `WriteAll`. Any other name is `Eolent.Validation.UnknownValue`: also the name of a department that exists but that the caller may not name, and every name in an application without the identity module. A person of one department may leave both out, as for a create. An entity with a field `department` of its own takes the id only.
- A row whose key (`--key`, or a lookup's code) a visible record has is skipped, so the same file can be sent again.
- A row that holds a property twice, in one or two spellings, is `Eolent.Validation.Invalid` on the spelling used last, and no value of it is taken.
- A secret is never imported.
- A wrong row is reported in `errors` of the `200` answer, and then nothing is created. `dryRun` reports the same without creating.
- The limit of rows is `eolent.import.max-rows`, 5,000 by default.

**A check rolls back the database only.** When a create does something else (a call to another service, a file outside the files module), take the import out of that entity, or register the undo with `BatchRollback`.
