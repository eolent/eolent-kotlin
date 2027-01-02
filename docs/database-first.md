# Screens over an existing database, from start to end

For a database that another application keeps using: Eolent reads it, you answer what the database cannot say, and you get screens with sign-in and permissions over its tables. The other application goes on unchanged. What each command does in detail is in the [README](../README.md#reading-an-existing-database); the rules are hub [ADR 0018](https://github.com/eolent/eolent/blob/main/docs/adr/0018-imported-entities.md). You need the command line ([getting started](getting-started.md#2-a-new-application-with-the-command-line)), a JDK 25, Docker for the database tests and Node.js for the screens. The examples use PostgreSQL, a schema `shop` and an application `Shop`.

## What is not safe

Read this before you switch writing on.

- **Both applications writing the same record.** Eolent refuses to save over a change made since the record was read (`412`). The other application checks nothing: a form it opened before your change saves over it, silently. Let one program write a table.
- **Business rules stay in the other application.** Eolent knows the constraints of the database, not the checks, the calculations and the follow-up writes (totals, stock, e-mails) of the other application's code. Switch writing on only for a table where a plain insert or update is all the other application would do, too.
- **No history of the other application's changes.** The audit log holds what was done through Eolent only.
- **Nothing is deleted** through Eolent unless you switch delete on for an entity (`delete`, only where writing is on). A delete removes the record from all its tables for good: the database's foreign keys can refuse it (`409`), and it does not know what else the other application does when it deletes.
- A list and a record show the database as it was when they were loaded.

## 1. A user that may only read

As the owner of the database:

```sql
CREATE ROLE reader LOGIN PASSWORD '<a password>';
GRANT USAGE ON SCHEMA shop TO reader;
GRANT SELECT ON ALL TABLES IN SCHEMA shop TO reader;
```

On MySQL: `CREATE USER 'reader'@'%' IDENTIFIED BY '<a password>'; GRANT SELECT, TRIGGER ON shop.* TO 'reader'@'%';` (MySQL shows triggers only to a user with `TRIGGER`).

## 2. The application and the import

**The screens need an `@eolent/web` release after `0.2.0-alpha.20`**, and `eolent web add` writes the version that your Eolent release pins. With `0.2.0-alpha.20` the screens of imported entities pass neither `npm run typecheck` nor `npm run build`: with that version leave out `eolent web add` and `--ui`, use the API, and skip section 9. `EOLENT_WEB_PACKAGE` with a newer web package is not enough, as the screens need the newer `@eolent/shell` too. Keep the folder `import/`: in a new application of a later release, `db import --module Sales --generate --ui` makes the module and its screens from the same answers.

```bash
java /tmp/Eolent.java new Shop && cd Shop      # --database mysql for MySQL; the launcher as getting started pins it
eolent() { java eolent/Eolent.java "$@"; }
# For screens, with a web kit after 0.2.0-alpha.20 only (see above); before the module, so that it gets them:
# eolent web add --auth own
read -rs EOLENT_DB_CONNECTION && export EOLENT_DB_CONNECTION
# a JDBC URL, for example jdbc:postgresql://localhost:5432/shop?user=reader&password=...   (or set nothing: the command asks)
eolent db import --module Sales --schema shop --tables customers,orders,order_lines
```

The import changes nothing in the database. It writes `import/Sales.import.json` (the report you edit), `import/Sales.import.md` (the same to read, with what is still to answer) and the adoption and rollback scripts. Take the tables of one area into one module; a module that refers to another is generated after it.

On MySQL the command needs the MySQL driver, which no Eolent artifact holds: build the application first (`./gradlew bootJar`) or name a jar with `--driver`.

## 3. Answers

Edit `import/Sales.import.json` and run the same `db import` again until nothing is left that stops `--generate`: names of tables and fields, the meaning of codes, which columns hold the time of create and of change, what each list is sorted and filtered by (`sortBy`, `filterBy`; the report names the columns among them that have no index, and none is added), the required columns of a table you want to write, and `compatibility[].answer`. **Every entity is read-only until you switch its `writing` on.**

Six answers change what people see on the screens:

- **What things are called** (`labels`). The column names of another application rarely read well. The report proposes a label for each entity and field, and you correct them there: `labels.entities.<Entity>.one` and `many`, `labels.fields["<table>.<column>"]`. Any text in your language; nothing is translated, and where the names are not English (`labels.language`: `other`) no plural is made. A coding agent can write them for you to check. A repeated import keeps what you changed; the rest follows the names file and the database (`labels.given` is Eolent's note of what they said: leave it).
- **What names a record** (`entities[].displayField`). The import suggests a name, then a description, then a code. Where it took the code and a text says it better, write the text: `"displayField": "description"`.
- **A code without a name** stays a code on the screens (`I`, `O`). The import cannot know what it means: write it beside the value, `"codes": [{ "value": "I", "name": "Invoiced" }, { "value": "O", "name": "Open" }]`, or take the names from a `--describe` file.
- **A number that people use**, such as an order number that is the table's key: where no field names a record, the report asks, and `"shown": { "answer": "yes", "property": "number" }` under the table's `key` shows it as a read-only field that names the record and is searched, sorted and filtered by. Without yes the key stays on the server. A running number tells whoever reads it how many records there are.
- **The columns of a list** (`entities[].columns`). Chosen for you: a code of the record, then references with a name, codes and states, amounts and dates. To choose yourself, write the property names in your order, for example `["customerId", "status", "total"]`. A list has a filter only on a column that it shows.
- **What the search box finds** (`entities[].searchBy`). It searches what names a record and, chosen for you, the columns of the list that are a code or a number by their name (`code`, `codigo`, `number`, `sku`) or unique alone; never a number of a person or of their money, and never a column with a list of values (filter by it). Write the property names to choose yourself. A search for a part of a text reads the whole table, also with an ordinary index; the report names the searched columns of large tables that have none. What is typed goes into the address of the request, which servers log.

The [table of what you can edit](../README.md#the-adoption-script) lists all of them.

## 4. The module and its screens

```bash
eolent db import --module Sales --generate          # add --ui after `web add`, for the screens
./gradlew build      # needs Docker for the database tests
```

This writes the module and its tests and registers it in the build. With `--ui` it also writes the screens, which need the web kit of the note in section 2. `GET /api/v1/me/access` is served by the identity module that every application has: nothing to add.

The page of a record shows the records of the same module that refer to it, such as the lines of a sale. Records of another module are not listed there. So to see the orders on the customer's page, import `customers` and `orders` into one module (name both in `--tables`); a module that is made is not merged with another later.

## 5. The adoption script

`import/Sales.adopt.postgresql.sql` adds the columns `eolent_id` (and on MySQL `eolent_version`) that the API needs. Read it, back up the database, try it on a copy with the other application's own tests, then run it as the owner of the tables, outside a transaction:

```bash
psql -v ON_ERROR_STOP=1 -f import/Sales.adopt.postgresql.sql
# MySQL: mysql --host <host> --user <owner> --password shop < import/Sales.adopt.mysql.sql     (never with --force)
```

`Sales.rollback.postgresql.sql` takes it back.

## 6. The application's database user

Create it, then run the statements under **Grants** in `import/Sales.import.md`: they give it the imported tables and a schema `eolent` of its own (on MySQL a database `eolent`) for the application's tables, so nothing of yours is mixed into the other application's schema.

```sql
CREATE ROLE eolent_app LOGIN PASSWORD '<another password>';
-- MySQL: CREATE USER 'eolent_app'@'%' IDENTIFIED BY '<another password>';
```

## 7. Run the host

The host makes its own tables when it starts. It runs against the other application's database (on MySQL against the database `eolent` of the same server):

```bash
export DB_URL=jdbc:postgresql://localhost:5432/shop        # MySQL: jdbc:mysql://localhost:3306/eolent
export DB_USER=eolent_app
read -rs DB_PASSWORD && export DB_PASSWORD
JAVA_HOME="$(eolent java-home)" && export JAVA_HOME && ./gradlew bootRun --args='--spring.profiles.active=dev'
```

It listens on port 8081 and prints a development token of the administrator. The profile `dev` is for your machine only; a deployment is described in the application's `DEPLOYMENT.md`.

## 8. Sign-in

The accounts and the login are your application's own. To try the screens, add `src/main/kotlin/com/example/shop/TrialLogin.kt`. It exists with the profile `dev` only, and knows one account, the administrator that `application-dev.properties` seeds:

```kotlin
package com.example.shop

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.util.UUID

@RestController
@Profile("dev")
class TrialLogin(
    private val tokens: OwnTokenIssuer,
) {
    @PostMapping("/api/v1/login")
    fun login(
        @RequestBody request: Map<String, String>,
    ): Map<String, String> {
        val password = System.getenv("TRIAL_PASSWORD")
        // Compared in constant time: a plain == stops at the first character that differs.
        val given = request["password"].orEmpty().toByteArray()
        if (password.isNullOrEmpty() || !MessageDigest.isEqual(given, password.toByteArray()) || request["email"] != "admin@shop.example") {
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unknown e-mail or password")
        }
        val admin = Caller(PrincipalKind.USER, UUID.fromString(DevTokens.ADMINISTRATOR), UUID.fromString(DevTokens.TENANT))
        return mapOf("token" to tokens.issue(admin, tenantClaim = false))
    }
}
```

**Do not copy this class into a profile that you deploy:** one shared password gives an administrator's token. Before anybody else uses the application, replace it with your own accounts, hashed passwords and a limit on attempts, or sign people in at an identity provider. (In a `multi` application leave out `tenantClaim = false`.)

## 9. The screens

Stop the host, set the password of the trial login, and start it again:

```bash
export TRIAL_PASSWORD='<choose one>'
./gradlew bootRun --args='--spring.profiles.active=dev'
```

and in another terminal:

```bash
(cd web && npm install)          # before `web sync`, which uses what it installs
java eolent/Eolent.java web sync
cd web && npm run dev            # http://localhost:5173
```

Sign in with `admin@shop.example` and the password you chose.

## Later

- A new column or table in the other application's database is not picked up by itself: run `db import` again. A module that exists is never rewritten, so a new field is added by hand or the module is generated anew from a clean folder.
- Restrict what people see with permissions: `<Module>.<Plural>.Read`, and `.Create` and `.Update` where writing is on, and `.Delete` where delete is on.
