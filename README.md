# eolent-kotlin

The Kotlin and Spring Boot implementation of [Eolent](https://github.com/eolent/eolent), an open-source framework for multi-tenant business applications. It implements the same language-neutral specification as the C# reference implementation, [eolent-dotnet](https://github.com/eolent/eolent-dotnet), and works with the same [React kit](https://github.com/eolent/eolent-react).

> **Status: alpha.** The artifacts are on Maven Central (group `com.eolentislabs.eolent`, from `0.1.0-alpha.1`). Anything may change between alphas; see [stability](docs/stability.md).

## What it is

- A kernel and the platform modules (identity, tenants, audit, localization) on Kotlin 2.4, Spring Boot 4.2 and JDK 25.
- PostgreSQL and MySQL, both tested on every change.
- The `eolent` command line and its MCP server: `eolent new`, `module add`, `entity add`, `import add`, `migrations`, `web add` and `web sync` write an application, its modules, entities and web screens.
- `eolent db import` reads an existing PostgreSQL or MySQL database, writes a report for its owner and, from the answered report, a module over the tables: see [below](#reading-an-existing-database).
- Checked by the [Eolent conformance suite](https://github.com/eolent/eolent/tree/main/conformance), the same black-box tests that the C# implementation passes, on both databases; the React kit's own browser tests run against it, and it signs people in with the reference identity provider.

When this repository and the [specification](https://github.com/eolent/eolent/tree/main/spec) disagree, the specification wins.

Start with [getting started](docs/getting-started.md); every setting is in the [configuration reference](docs/configuration.md).

## Reading an existing database

`eolent db import` is the first step of putting screens over the tables of a database that another application keeps using (hub [ADR 0018](https://github.com/eolent/eolent/blob/main/docs/adr/0018-imported-entities.md)). It reads one schema of PostgreSQL or MySQL 8.4 and 9.7 and **never changes the database**: it writes the report and the [adoption script](#the-adoption-script), which you run. With every question answered, [`--generate`](#the-generated-module) writes a module over the tables. [Screens over an existing database](docs/database-first.md) takes you through all the steps, sign-in included.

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

### The adoption script

`import/Shop.adopt.<database>.sql` adds what the API needs: `eolent_id` with a default on the root tables, filled in batches, then required and unique, and on MySQL `eolent_version`, a time to the microsecond that the database sets on every change. `eolent` writes it and **never runs it**; `Shop.rollback.<database>.sql` undoes it.

- **Back up first**, try it on a copy with the other application's own tests, and read what the header says is not answered.
- **PostgreSQL:** as the owner of the tables, outside a transaction: `psql -v ON_ERROR_STOP=1 -f Shop.adopt.postgresql.sql`. The text is the one the .NET command line writes.
- **MySQL:** `mysql --host <host> --user <user> --password <database> < Shop.adopt.mysql.sql`, never with `--force`. The user needs `SELECT, INSERT, UPDATE, CREATE, ALTER, INDEX` on the tables; no `CREATE ROUTINE`. The identifier is a random UUID (version 4). The binary log must be in row format (the default) or mixed: in statement format a replica would make other identifiers, also for the other application's own inserts, so the script stops before its first change. Keep it so afterwards.
- **It can be run again** after a stop at any statement. MySQL has no transaction around a change of a table and no loop outside a stored routine: a change that depends on what is there is a prepared statement, and the fill is one `UPDATE` per 5,000 rows, written for twice the rows that were counted. When rows are left, the script stops and says to run it again.
- **Locks on MySQL:** every change lets writes go on. A statement waits a second for a table in use, and then the script stops instead of making the other application queue; run it again when the long transaction has ended. A table that MySQL cannot change that way (one with a `FULLTEXT` index) stops the script at its first change, with MySQL's message.
- **Added columns are marked** with a column comment. So an import without its earlier report still writes a rollback that removes them. A column `eolent_id` or `eolent_version` without the mark is somebody else's: no script changes or removes it. A rollback script with steps is never replaced by one without.

What you edit in the JSON report:

| Where | What |
|---|---|
| `tables[].decision` | `skip` leaves a table out |
| `tables[].key.shown` | where the report asks: `answer` `yes` or `no` (people use the key as a number), `property` (`number`); after `yes` a read-only field that names the record and is searched, sorted and filtered by |
| `tables[].columns[]` | `property` (the field's name), `use` (`skip` to leave a column out, `readOnly`), `codes[].name`, `timestamp.confirmed`, `required.answer` (`request`, `fixed` with `value`, `timeOfCreate`, `timeOfChange`), `declaredReference` (`table`, `answer`: `yes` or `no`) |
| `entities[]` | names, `requiredParts` and `optionalParts` (`chosenBy`, `value`) of a record over several tables, `writing`, `delete`, `displayField`, `columns` (of the list after the one that names the record, in your order; absent, they are chosen), `searchBy` (the texts that `q` searches besides what names the record; absent, the text columns of the list that are a code or a number by their name or unique alone; never a column with a list of values), `sortBy` and `filterBy` (what the list is sorted and filtered by besides `id`: property names, `createdAt`, `updatedAt`) |
| `compatibility[].answer` | `safe` or `breaks` |

`--describe <file>` takes names and the meaning of codes from a description, without touching what you changed:

```json
{ "tables": {
  "parties": { "columns": { "kind": { "codes": { "P": "Person", "C": "Company" } } } },
  "party_persons": { "partOf": { "chosenBy": "kind", "value": "P" } },
  "party_customers": { "entity": "Buyer" } } }
```

### The generated module

```bash
java eolent/Eolent.java db import --module Shop --generate --dry-run   # lists the files
java eolent/Eolent.java db import --module Shop --generate
java eolent/Eolent.java db import --module Shop --generate --ui        # and the screens, after eolent web add
```

It reads `import/Shop.import.json` and connects to nothing. While a question is open it writes nothing, and a module that exists is never rewritten: the code is yours after the first run.

- **What it writes:** `modules/shop` with a row class per table, an entity per entity of the report, read-only unless its writing is switched on (`GET /api/v1/party-customers` and `/{partyCustomerId}`, a permission `Shop.PartyCustomers.Read`, operations marked `x-eolent-imported`), its screen definition, and `ShopImportTest`, which makes the tables from the report on a real database and reads the module over HTTP. A module that writes also gets `ShopWriteTest`: what happens when the other application changes, removes, adds or holds a row of a record between the read and the write, or when an insert into a further table fails. A module that refers to another one is generated after it.
- **The records belong to one tenant** (hub [ADR 0017](https://github.com/eolent/eolent/blob/main/docs/adr/0017-bound-tenant-entities.md)). A multi-tenant application names it in `eolent.bound-tenants.shop`, or the host does not start; the command prints the line.
- **The tables are not in your migrations.** Run the adoption script on the database first. `/health/ready` also asks for these tables, so the application's own test, which has an empty database, is changed to ask `/health/live`.
- **Changes that the other application makes are not shown in the history of a record.**
- **A reference that no foreign key enforces is optional** in the API: a row that names a missing record is shown without it. A reference to a table that has no entity gets no property.
- **Times without a zone** are read as the column holds them, in the zone `shop.time-zone` (an IANA name, UTC by default). Dates are read as they are.
- **The key of a table never leaves the server** unless you say that people use it as a number (`key.shown`). Lists are in the order of the key and page by a cursor. A list is also searched (`q`: the field that names a row, or, for an entity that no text names, the last eight characters of its id, four or more of them), filtered by `id`, the references and the codes, and sorted by the field that names a record and by its time of creation, each named in the report (`sortBy`, `filterBy`; change them before `--generate`). The report names the sorted and filtered columns that no index starts with: they work and read the whole table, and no index is added.
- **Writing** is switched on per entity in the report (`writing.enabled`, after its two questions), and each required column needs an answer. The entity then has `POST` and `PATCH` (JSON Merge Patch, `If-Match`), the permissions `.Create` and `.Update`. A create writes all the tables of the record or none; a change locks its rows, the root first, and then compares the version. A unique index answers `409 Shop.Product.Duplicate`, any other rule of the database `409 Eolent.RefusedByDatabase` without its message. Delete is not generated.
- **What keeps writing off:** an entity over the root alone; a key that is not a UUID and that the database does not give (on MySQL only `AUTO_INCREMENT` counts; the report lists such tables); a table without transactions; a required column without an answer; a column that refers to a table that is not imported. The application's database user needs the grants of the report.
- **The application's database user** gets what the report's grants say, and its own tables go into a database (MySQL) or schema (PostgreSQL) `eolent`, beside the other application's: the grants create it, and on PostgreSQL make it the user's `search_path`. So an application can be put into the very database, also the schema `public`, that the other one uses. On MySQL the other application's schema is a database of its own on the same server, and a host whose URL names it does not start, because its migrations refuse a schema that is not empty. MySQL enforces a foreign key only for rows written while `foreign_key_checks` is on.

## Building

Needs JDK 25 and Docker. `./gradlew build` compiles and runs the unit tests; see [AGENTS.md](AGENTS.md) for the database tests and the layout.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## Security

See [SECURITY.md](SECURITY.md).

## License

Apache License 2.0. See [LICENSE](LICENSE).
