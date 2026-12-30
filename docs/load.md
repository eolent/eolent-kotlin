# Loading the data of an old application

A load moves the records of an application that is being replaced into an Eolent application (hub `spec/load.md`, ADR 0045). The records go in through the application's own creates, so every rule of a module holds; a second run updates what changed; a check compares the old data with the new; a close ends it.

The load is a program of its own, the Gradle project `loader/`, on the application and its modules: a writer per entity calls its use cases. The host never depends on `eolent-kernel-load`, and a web application that serves requests refuses to start with it.

## Start

1. Describe the old database: `eolent db import` writes `import/<Module>.import.json` where the command line has it; without a report, write a description file that names tables, entities and columns.
2. `eolent load add [--source <name>] [--describe <names.json>]` makes `loader/`, `load/mapping.json` and the load key in `load/load-key.env`.
3. Read `load/gaps.md`: every table, column and required field the command could not fill in. Finish the mapping by hand; add the writers that are missing to `loader/.../LoadWriters.kt`.

The tables of a load (`eolent_load_*`) come with the kernel's migrations. An application that applies its migrations apart from its start applies them first, as for every new version.

`load add` keeps every file that exists. The generated mapping assumes the time zone UTC, maps columns to fields of the same name, turns a foreign key into a `ref`, and writes a count per entity and a sum per decimal field, by month where the record has a date. It is a first draft: the checks are what the person accepts the load by, so read them.

It does not fill in users (`"users"` needs a `LoadUserDirectory` bean), number series, merge rules, joins of a record that lies over several tables, transforms, or the owner of an owned record.

A description file alone:

```json
{ "tables": { "customer": { "entity": "Customer", "columns": { "full_name": { "property": "Name" } } } } }
```

## Variables

The load program starts as the application does, with its settings and profile (`SPRING_PROFILES_ACTIVE`), and listens on no port.

| Variable | What |
|---|---|
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | The database of the application that is loaded. |
| `EOLENT_LOAD_SOURCE` | The old database, a JDBC URL of PostgreSQL or MySQL. Give the load a user that only reads. `--folder <folder>` reads `<table>.json` files instead. |
| `EOLENT_LOAD_KEY` | The load key, for a run: `set -a; . load/load-key.env; set +a`. The ids of the loaded records come from it: keep a copy outside the repository, never commit it. |
| `EOLENT_LOAD_TENANT` | The tenant, or `--tenant <id>`. |

A MySQL source needs the MySQL driver, which no Eolent artifact brings: add `runtimeOnly("com.mysql:mysql-connector-j")` to `loader/build.gradle.kts`.

## Commands

| Command | What it does |
|---|---|
| `eolent load plan` | Reads and transforms everything, writes nothing, and says what would be rejected, marked, merged and left out, which entities have no `"import"` in their manifest, and whether the source user can write. |
| `eolent load duplicates` | Writes `load/merge.csv`: groups of duplicates by the mapping's `merge` rules. A person confirms them in the file. |
| `eolent load run` | Loads. `--overwrite <Module.Entity>` and `--delete-gone` change or delete what a second run would otherwise keep; without a terminal they also need `--confirm-changes`. |
| `eolent load check` | Compares old and new, and writes `load/report/report.html` and `report.json`. A difference fails until it is accepted in `load/accepted.json` with its amount and a reason. |
| `eolent load close` | Ends the load after a passed check; asks for a yes, or `--confirm`. A later run needs `--reopen`. |

Each takes `--json`; `--dry-run` writes nothing (`run --dry-run` is a plan; a dry check does not count for a close). The `eolent` command passes no terminal on, so it cannot ask: run the program itself to be asked (`./gradlew :loader:installDist`, then `loader/build/install/loader/bin/loader close`). Run that way, the program writes the answer to standard output and the application's log to standard error.

An agent passes `--confirm` or `--confirm-changes` only with the consent of the person whose data it is.

## Personal data

`load/users.csv`, `load/merge.csv` and `load/report/` hold personal data: they are readable by their owner only and `load add` puts them in `.gitignore`. The load writes no value of an old record to a log.

## Large databases

`tools/measure-load.sh` measures every command on PostgreSQL over a large old database.

## Nobody writes during a check

`check` reads the new data in many statements, not in one state of the database. Keep the application closed to writes from the start of the check to the close: a report holds only if nobody wrote meanwhile, and says so. A record written during a check can be missed or counted in one check and not in another.

## What only a run shows

`plan` does not write, so unique values, references the database enforces and the rules of the modules show only in a run. Rehearse into a database that is thrown away.
