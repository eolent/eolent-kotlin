# Loading the data of an old application

A load moves the records of an application that is being replaced into an Eolent application (hub `spec/load.md`, ADR 0045). The records go in through the application's own creates, so every rule of a module holds; a second run updates what changed; a check compares the old data with the new; a close ends it.

The load is a program of its own, the Gradle project `loader/`, on the application and its modules: a writer per entity calls its use cases. The host never depends on `eolent-kernel-load`, and a web application that serves requests refuses to start with it.

## Start

1. Describe the old database: `eolent db import` writes `import/<Module>.import.json` where the command line has it; without a report, write a description file that names tables, entities and columns.
2. `eolent load add [--source <name>] [--describe <names.json>]` makes `loader/`, `load/mapping.json` and the load key in `load/load-key.env`. With a report, a names file says which entity and field a table or column is, before what the report reads. A table is named as it is, or `<Module>.<table>` where the reports of two modules have a table of one name. A name that is no table or column of the reports is listed in what `load add` answers. When no table has the name of an entity of the application, `load add` writes nothing but a proposal, `load/names.json`: the names as the tool reads them and `"?"` where you decide. Fill it in and run `load add --describe load/names.json`; what stays `"?"` is not loaded. A proposal that you delete is not made again: `load/added.txt` remembers it.
3. Read `load/gaps.md`: every table, column and required field the command could not fill in. Finish the mapping by hand; add the writers that are missing to `loader/.../LoadWriters.kt`.

The tables of a load (`eolent_load_*`) come with the kernel's migrations. An application that applies its migrations apart from its start applies them first, as for every new version.

`load add` keeps every file that exists. The generated mapping assumes the time zone UTC, maps columns to fields of the same name, turns a foreign key into a `ref`, and writes a count per entity and a sum per decimal field, by month where the record has a date. A column of numbers or text that goes into a field with fixed values gets a `map`, with the codes the report read, and `gaps.md` says what is left to fill in: each `"?"`. It is a first draft: the checks are what the person accepts the load by, so read them.

It does not fill in users (`"users"` needs a `LoadUserDirectory` bean), number series, merge rules, joins of a record that lies over several tables, transforms, or the owner of an owned record.

A description file alone:

```json
{ "tables": { "customer": { "entity": "Customer", "columns": { "full_name": { "property": "Name" } } } } }
```

## Old change history

`"history"` in the mapping carries the old tables of changes into the audit log (hub `spec/load.md` section 7.2): each old change of a loaded record becomes one entry with its old time, the system as the actor and, when the old log names its users by a number or a UUID, that id. No name or address is carried. `load add` writes no `"history"`: which columns are safe to carry is a person's decision.

```json
"history": [
  { "entity": "Sales.Invoice", "table": "bills", "from": "bill_log", "key": ["id"], "record": ["bill"],
    "at": "changed_at", "user": "changed_by",
    "kind": { "column": "action", "map": { "I": "create", "U": "update", "D": "delete" } },
    "changes": [ { "field": "total", "old": "old_value", "new": "new_value", "when": [{ "column": "field", "equals": "total" }] } ] }
]
```

`table` is the name in the record's legacy identifiers (the entry's `alias` or `from`). A secret or sensitive field, a reference, any id, and a text or JSON field whose change does not say `"confirmed": true` are recorded only as changed, with no values; so is a value that cannot be read as the field. `plan` lists which fields would carry their values. The application needs the audit module. A change is published once, also when the old row changes later.

`--history-retention-days <n>` (of `plan` and `run`) is the retention of your audit log: an older change is listed (`expired-history`) and not written. Without it none counts as old. Such a change is not remembered: a later run without the option, or with a longer period, publishes it.

## Old files

`"files"` adds the files of the old application to the loaded records through the files module, with its rules for names, types, sizes and scanning (section 11.2). `load add` writes no `"files"`.

```json
"files": [ { "entity": "Sales.Invoice", "table": "bills", "from": "scans", "record": ["bill"], "path": "path", "name": "title", "folder": "old-files" } ]
```

A relative `folder` starts at the folder of the mapping file. A path that leads outside the folder, also through a link, is refused and listed; a missing file is listed; neither stops the run. The same path with the same content on the same record is added once, also after a person removed the file; a changed file is added as a further one.

The entity needs files in the application (`eolent attachments add <Module> <Entity>`), and the load program needs to know where the application keeps them, like the application itself: set `EOLENT_FILES_FOLDER`, or start it with the profile that sets `eolent.files.folder` (`SPRING_PROFILES_ACTIVE=dev` in development).

## A row with nothing to write

A writer can leave a row out, for an old row for which there is nothing to write: its create calls `LoadRecord.leaveOut(code)` with a code that the writer names in `LoadWriter.mayLeaveOut`. Nothing is written, the row counts as left out, the report lists it with the code, and the next run asks again.

## Lines of a record

The lines of a record (`entity add --lines-of`) are loaded by an entry of their own, one old row one line. `entity add --lines-of` writes their loading operation (`<Line>Loading`, for a load program only: no API has it), and `load add` writes the entry.

- The mapping names the record in the id field of the line (`orderId`), with `ref` to the record's entity.
- A line goes to the place of its `position` where the mapping maps one, else after the last line of its record, in the order of `key`.
- The amounts and the record's total are computed from the stored lines by the function a save uses. Where the old data keeps a total of its own, compare it with a sum check on the record's total.
- More lines than `eolent.lines.max-per-record` are rejected (`Eolent.Validation.OutOfRange`), and so is a line that the old data moved to another record (`Eolent.Validation.Invalid`).
- A line has no version: the load keeps a fingerprint of its stored values. A second run updates a line nobody changed, keeps a person's change and lists a deleted one. `--delete-gone` does not delete lines.

Lines that an earlier release wrote have no loading operation: run the same `entity add <Line> --module <Module> --lines-of <Record>` again, with the `--field` and `--total` of the first time. It adds the two missing files and keeps the others.

## Variables

The load program starts as the application does, with its settings and profile (`SPRING_PROFILES_ACTIVE`), and listens on no port.

| Variable | What |
|---|---|
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | The database of the application that is loaded. |
| `EOLENT_LOAD_SOURCE` | The old database, a JDBC URL of PostgreSQL or MySQL. Give the load a user that only reads. `--folder <folder>` reads `<table>.json` files instead. |
| `EOLENT_LOAD_KEY` | The load key, for a run: `set -a; . load/load-key.env; set +a`. The ids of the loaded records come from it: keep a copy outside the repository, never commit it. |
| `EOLENT_LOAD_TENANT` | The tenant, or `--tenant <id>`; a single-tenant application needs neither. |

A MySQL source needs the MySQL driver, which no Eolent artifact brings: add `runtimeOnly("com.mysql:mysql-connector-j")` to `loader/build.gradle.kts`.

## Commands

| Command | What it does |
|---|---|
| `eolent load plan` | Reads and transforms everything, writes nothing, and says what would be rejected, marked, merged and left out, which entities have no `"import"` in their manifest, and whether the source user can write. |
| `eolent load duplicates` | Writes `load/merge.csv`: groups of duplicates by the mapping's `merge` rules. A person confirms them in the file. |
| `eolent load run` | Loads. `--overwrite <Module.Entity>` and `--delete-gone` change or delete what a second run would otherwise keep; without a terminal they also need `--confirm-changes`. A record is gone when no old row that the mapping reads and keeps has its key: a row that `where` now leaves out counts too, so check the list of `gone` records of a run before you add `--delete-gone`, above all after you narrowed a `where`. The confirmation and the report count the two cases apart: an old row that is no longer there, and one that is there but left out. |
| `eolent load check` | Compares old and new, and writes `load/report/report.html` and `report.json`. A difference fails until it is accepted in `load/accepted.json` with its amount and a reason; a rejected row with its `entity`, `legacyId` and the `code` of the rejection; a conflict with `entity` and `legacyId`. The old side of a check reads its table itself: an entry's `where` does not apply to it, so say with the check's `only` which old rows it counts. |
| `eolent load close` | Ends the load after a passed check; asks for a yes, or `--confirm`. A later run needs `--reopen`. |

An entity that the mapping loads, no check names and no check in code says it compares (`LoadCheck(id, compares = listOf("Sales.Invoice"))`) is compared by what can be compared without one: that every old row has its record (`rows:<Module.Entity>`), the sum of each decimal field that a plain `column` fills (`sum:<Module.Entity>.<field>`), and each old row against its record, value by value (`values:<Module.Entity>.<field>`: how many records had a value in the old row, and how many of them hold it). A record that differs is listed with `value-differs` and the field. A reference is compared by the record it points to, and what a module keeps in other tables, such as the lines of a document, by the number of items and the sums of their amounts (`rows:<Module.Entity>.<field>`, `sum:<Module.Entity>.<field>.<member>`), where its writer says how to read them (`LoadWriter.parts`). `LoadWriter.stored` says how to read a value that the record does not hold in a property of the same name. A difference is accepted like any other. The report lists the entity in `notCompared`, with the fields that were compared and, in `uncompared`, those that were not: such a field with no way to read it, and a user. Also not compared: a field, or a list kept in other tables, that the old row leaves empty, and the values of a row that was merged into another or that is a conflict, and a reference to a row that has no record, where the record holds none. Add a check for what matters. A writer says how it reads what the record does not hold under the same name (`LoadWriter.stored`), what is kept in other tables (`LoadWriter.parts`) and how it stores a text that it does not keep as given, such as a number without its punctuation (`LoadWriter.asStored`).

Each takes `--json`; `--dry-run` writes nothing, with one exception: a `check --dry-run` that fails takes the pass of an earlier check away. (`run --dry-run` is a plan; a dry check does not count for a close.) The `eolent` command passes no terminal on, so it cannot ask: run the program itself to be asked (`./gradlew :loader:installDist`, then `loader/build/install/loader/bin/loader close`). Run that way, the program writes the answer to standard output and the application's log to standard error.

A run that stops goes on when it is started again. When a commit fails and the database did not say that it refused it (a lost connection, a server that shuts down), the load does not write that batch again, because it may have arrived: the run stops, and the next one finds what did.

An agent passes `--confirm` or `--confirm-changes` only with the consent of the person whose data it is.

## When a command stops

A command that stops says the type of the error, the code of the database and what to do about it. It never prints the message of the database, which can repeat a value of a record; `--verbose` adds where in the code the error was thrown. What the batches before committed stays, and the same command goes on.

## Unique values

`plan` names the rows that a unique rule will refuse: two old rows with one value of a property that only one record may hold, and a value that a record of the application holds already. It lists the entity, the fields, the code of the rule and the old rows, never the value, and it counts the rows that would be rejected only because the row they refer to is. For each unique rule it reads the records of the entity that the application already holds once more, page by page. There is no option that loads such rows anyway: merge them (a rule in `merge`, then `duplicates`, then confirm the groups), or map the field so that the values differ.

The rules it knows are the unique indexes of the database over columns of fields that a mapping sets, and the rules that a writer declares for what a module checks in its code:

```kotlin
LoadWriter(
    // ...
    unique = listOf(LoadUniqueRule(listOf("taxNumber"), "Parties.Company.TaxNumberExists") { it.replace(" ", "").uppercase() }),
)
```

An index with a condition is read only when the condition is made of "is not null" and "not deleted" (`is_deleted = false`) parts joined by AND; one that leaves deleted records out is compared with the records that are not deleted. Texts are compared as the columns compare them: on MySQL without case, and without accents, where the collation of the column says so.

## A create can run twice

The load writes a batch of rows in one transaction. When a row of it fails, the whole batch is rolled back and written again with each row on its own, so that the bad row is rejected alone. The application's create therefore runs again for the rows of such a batch. What it changes in the database is rolled back with the batch; what it does outside the database (a file, a call to another service, a value kept in memory) is registered to be undone with `BatchRollback`, or is left out while `LoadScope.isActive`.

## Erased records

A row that refers to a record that was erased here is rejected with `Eolent.Load.ReferenceErased` and the name of the field, also when the record had been merged into the erased one. It tells an erasure apart from a reference that the mapping gets wrong (`Eolent.Validation.UnknownValue`).

## Personal data

`load/users.csv`, `load/merge.csv` and `load/report/` hold personal data: they are readable by their owner only and `load add` puts them in `.gitignore`. The load writes no value of an old record to a log.

The database also keeps legacy identifiers: in the load map, until the record is erased, and in `eolent_load_line`, with what the last run said about old rows. A rejected row has no record, so no erasure removes its line: it stays until the next run of the source, also after the load is closed, because `check` reads it.

An erasure of a loaded record takes a passed check away: the check saw a record that is gone. Run `check` again before `close`; the old row is still there, so accept the difference.

## Large databases

Measured on PostgreSQL with `tools/measure-load.sh`: a test application with 20,000 customers and 200,000 invoices, four fifths of them with a paid date. The machine was a laptop with 10 processor cores, busy with other work (load average 30 to 90), and PostgreSQL in a container with 8 GB. The times are those of one run: do not compare them with the figures of an earlier version of this page, which were taken under another load on the machine. Memory is the peak of the whole process, the runtime included; the heap was at most 512 MB.

| Command | Time | Memory (heap) |
|---|---|---|
| `plan` | 9 s | 569 MB (223 MB) |
| `run`, the first | 13 min | 550 MB (183 MB) |
| `run` again, nothing changed | 15 s | 510 MB (152 MB) |
| `check` | 7 s | 492 MB (137 MB) |
| `duplicates` | 0.2 s | 485 MB (46 MB) |
| the counting pass of `run` with overwrite | 3 s | 530 MB (173 MB) |

- The first run waits for the database: every record is created by the application's own create, one row at a time. A batch is written without a savepoint per row and the load's own tables once per batch, so an invoice of this test application costs about 3 round trips (its create's own statements). A run with nothing changed does not read record by record.
- Memory grows little with the rows: the tool keeps a short key of each row, not the row and not the load map.
- What does grow: `duplicates` keeps the rows of the entities that have a merge rule; `plan`, `run` and `check` keep what they report about single rows (rejected, marked, listed), `plan` also each reference of a `later` field until everything is read and, for each unique rule, the values with the rows that hold them, and `check` the merged rows of an entity it compares.

## Nobody writes during a check

`check` reads the new data in many statements, not in one state of the database. Keep the application closed to writes from the start of the check to the close: a report holds only if nobody wrote meanwhile, and says so. A record written during a check can be missed or counted in one check and not in another.

## What only a run shows

`plan` does not write, so the rules of the modules, references the database enforces and unique values that neither an index nor a writer declares show only in a run. Rehearse into a database that is thrown away.
