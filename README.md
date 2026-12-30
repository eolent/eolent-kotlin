# eolent-kotlin

The Kotlin and Spring Boot implementation of [Eolent](https://github.com/eolent/eolent), an open-source framework for multi-tenant business applications. It implements the same language-neutral specification as the C# reference implementation, [eolent-dotnet](https://github.com/eolent/eolent-dotnet), and works with the same [React kit](https://github.com/eolent/eolent-react).

> **Status: alpha.** The artifacts are on Maven Central (group `com.eolentislabs.eolent`, from `0.1.0-alpha.1`). Anything may change between alphas; see [stability](docs/stability.md).

## What it is

- A kernel and the platform modules (identity, tenants, audit, localization) on Kotlin 2.4, Spring Boot 4.2 and JDK 25.
- PostgreSQL and MySQL, both tested on every change.
- The `eolent` command line and its MCP server: `eolent new`, `module add`, `entity add`, `import add`, `migrations`, `web add` and `web sync` write an application, its modules, entities and web screens.
- `eolent db import` reads an existing PostgreSQL or MySQL database and writes a report for its owner: see [below](#reading-an-existing-database).
- Checked by the [Eolent conformance suite](https://github.com/eolent/eolent/tree/main/conformance), the same black-box tests that the C# implementation passes, on both databases; the React kit's own browser tests run against it, and it signs people in with the reference identity provider.

When this repository and the [specification](https://github.com/eolent/eolent/tree/main/spec) disagree, the specification wins.

Start with [getting started](docs/getting-started.md); every setting is in the [configuration reference](docs/configuration.md).

## Reading an existing database

`eolent db import` is the first step of putting screens over the tables of a database that another application keeps using (hub [ADR 0018](https://github.com/eolent/eolent/blob/main/docs/adr/0018-imported-entities.md)). It reads one schema of PostgreSQL or MySQL 8.4 and 9.7 and **never changes the database**. It does not generate a module or a script yet.

```bash
export EOLENT_DB_CONNECTION='jdbc:postgresql://localhost:5432/shop?user=reader&password=...'
java eolent/Eolent.java db import --module Shop --schema shop --dry-run   # reads, writes nothing, lists the files
java eolent/Eolent.java db import --module Shop --schema shop             # the report
export EOLENT_DB_CONNECTION='jdbc:mysql://localhost:3306/shop?user=reader&password=...'
java eolent/Eolent.java db import --module Shop --driver build/libs/app.jar
```

- **The connection string** is a JDBC URL in an environment variable (`EOLENT_DB_CONNECTION`, or the one `--connection` names), or is asked for without echo. It is never an argument and is in no file, message or report. A password with `&`, `#`, `%` or `+` is written percent-encoded in the URL. Read with a user that may only read: the session is read-only in the database itself, with a statement and a lock timeout.
- **Schema:** `--schema`, else the one of the earlier report, else `public` on PostgreSQL and the database of the URL on MySQL, where a schema is a database. `--tables a,b` imports only those.
- **What is read of the rows:** counts, the distinct values of short code columns (up to 12 values of at most 10 characters that repeat) for you to name, and, on MySQL, whether a column holds zero dates, other numbers than 0 and 1 in a yes/no, or numbers too large. Columns that look like a name, an address, an e-mail address, free text, a secret, or who did something or whose a row is (`owner`, `created_by`, `sales_rep`) give no codes. A table of 2,000,000 rows or more is not counted or read through; the report says under its risks what was left unchecked.
- **MySQL needs its driver**, which is in no Eolent artifact (its licence, hub [ADR 0014](https://github.com/eolent/eolent/blob/main/docs/adr/0014-kotlin-spring-implementation.md)): `--driver` takes the Connector/J jar or the jar of a built application; without it, a built application below the current folder is used (`./gradlew bootJar`). The command runs code of that jar.
- **MySQL triggers** are shown only to a user with the `TRIGGER` privilege; without it the report says that they may be missing.
- **Files:** `import/Shop.import.json` is the report a person edits; `import/Shop.import.md` shows the same and lists what is still to answer. A repeated import keeps your answers, and on an unchanged database changes nothing. A table that is left out keeps them for when it is imported again. The key cannot be left out, and a column the database computes or generates cannot be a `field`: the import stops and names it. The format is the one of the .NET command line.
- **Not imported:** views, tables without a primary key, composite primary keys, partitioned and foreign tables, Django's and migration tools' own tables. Columns of other types than text, whole numbers, decimal, boolean, date, date and time and UUID are left out, and so are columns that look secret. Tables whose primary keys refer to each other get no entity, and the report says so.
- **Row-level security (PostgreSQL):** where it applies to the user that reads, the codes and counted values are of the rows that user sees, and the number of rows is the database's own estimate of all rows when that is larger. The report says so for each such table; read with a user that sees every row. On MySQL `tinyint(1)` and `bit(1)` are yes/no, `binary(16)` is a UUID, `enum` is text with codes and `set` is left out. A MyISAM table is never switched to writing. Such a policy limits the application's own database user too, which the report says among its risks.
- **A reference without a foreign key** (hub ADR 0018, decision 19): where a column's name and type suggest it (`customer_id` and a table of customers), the report asks, and you can write `declaredReference` yourself. It holds only after `"answer": "yes"`. The property is optional, because nothing keeps the target there; the report counts the rows that name none. A column that refers to a table you leave out is left out too, with the reason.

What you edit in the JSON report:

| Where | What |
|---|---|
| `tables[].decision` | `skip` leaves a table out |
| `tables[].columns[]` | `property` (the field's name), `use` (`skip` to leave a column out, `readOnly`), `codes[].name`, `timestamp.confirmed`, `required.answer` (`request`, `fixed` with `value`, `timeOfCreate`, `timeOfChange`), `declaredReference` (`table`, `answer`: `yes` or `no`) |
| `entities[]` | names, `requiredParts` and `optionalParts` (`chosenBy`, `value`) of a record over several tables, `writing`, `delete`, `displayField` |
| `compatibility[].answer` | `safe` or `breaks` |

`--describe <file>` takes names and the meaning of codes from a description, without touching what you changed:

```json
{ "tables": {
  "parties": { "columns": { "kind": { "codes": { "P": "Person", "C": "Company" } } } },
  "party_persons": { "partOf": { "chosenBy": "kind", "value": "P" } },
  "party_customers": { "entity": "Buyer" } } }
```

## Building

Needs JDK 25 and Docker. `./gradlew build` compiles and runs the unit tests; see [AGENTS.md](AGENTS.md) for the database tests and the layout.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

See [SECURITY.md](SECURITY.md).

## License

Apache License 2.0. See [LICENSE](LICENSE).
