package com.eolentislabs.eolent.load.contract

import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.load.JdbcLoadSource
import com.eolentislabs.eolent.load.LoadFailedException
import com.eolentislabs.eolent.load.LoadMapping
import com.eolentislabs.eolent.load.LoadRefusedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.DriverManager
import java.time.Instant

private val OLD_MAPPING =
    """
    { "mappingVersion": "1", "source": "oldshop", "timeZone": "America/Sao_Paulo",
      "secretColumns": ["clients.password_hash"],
      "entities": [
        { "target": "Sales.Customer", "from": "clients", "key": ["id"],
          "join": [{ "table": "client_details", "column": "client_id", "equals": "id" }],
          "fields": { "code": { "column": "code" }, "name": { "join": ["first", "last"] }, "note": { "column": "client_details.note" } } },
        { "target": "Sales.Invoice", "from": "bills", "key": ["id"],
          "where": [{ "column": "state", "equals": "I" }],
          "fields": { "customerId": { "ref": "Sales.Customer", "column": "client_id" }, "number": { "column": "no" }, "total": { "sum": ["net", "tax"] },
                      "issuedOn": { "column": "issued" }, "paidAt": { "column": "paid" } } }
      ] }
    """.trimIndent()

/** The reader of an old database, of the same kind as the application's: PostgreSQL or MySQL. */
@Suppress("FunctionNaming")
class LoadSourceContractTest : LoadHarness() {
    private fun url(database: String): String {
        val separator = if ('?' in database) "&" else "?"
        return "$database${separator}user=${LoadDatabase.user}&password=${LoadDatabase.password}"
    }

    private fun execute(
        database: String,
        vararg statements: String,
    ) {
        DriverManager.getConnection(database, LoadDatabase.user, LoadDatabase.password).use { connection ->
            connection.createStatement().use { statement -> statements.forEach(statement::execute) }
        }
    }

    private fun oldDatabase(): String {
        val database = LoadDatabase.create()
        val mySql = LoadDatabase.isMySql
        val clients = (1..6).joinToString { "($it, 'C$it', 'Jana', 'Novakova-$it', 'SECRET-HASH')" }
        val bills =
            (1..4).joinToString {
                "($it, 1, 'INV-$it', 10.5, 0, '2024-03-05', '2024-03-06 10:00:00', '${if (it == 3) "X" else "I"}', 'k')"
            }
        execute(
            database,
            // MySQL keeps a date that is none only when its session allows it.
            if (mySql) "set session sql_mode = ''" else "select 1",
            "create table clients (id int primary key, code text, first text, last text, password_hash text)",
            "create table client_details (client_id int, note text)",
            "create table bills (id int primary key, client_id int, no text, net numeric(12,2), tax numeric(30,4), " +
                "issued date, paid ${if (mySql) "datetime" else "timestamp"}, state char(1), api_key text)",
            "insert into clients values $clients",
            "insert into client_details values (1, 'first note'), (2, 'one'), (2, 'two')",
            "insert into bills values $bills",
            // A value that cannot be read as what it says it is.
            if (mySql) {
                "update bills set issued = '0000-00-00' where id = 4"
            } else {
                "update bills set tax = 'NaN' where id = 4"
            },
        )
        return database
    }

    private fun withQuery(query: String): String =
        OLD_MAPPING.replace(""""from": "clients",""", """"from": "clients", "query": "$query",""")

    private fun clientsIn(database: String): Long =
        DriverManager.getConnection(database, LoadDatabase.user, LoadDatabase.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("select count(*) from clients").use {
                    it.next()
                    it.getLong(1)
                }
            }
        }

    // What PostgreSQL checks only at the commit must still be found at the row: a unique rule, a reference and a trigger
    // of the owner's database, each deferred.
    @Test
    fun `a rule that is checked only at the commit rejects its row alone`() {
        assumeFalse(LoadDatabase.isMySql)
        val host = host()
        execute(
            host.url,
            "alter table sales_customer add constraint customer_name_once unique (name) deferrable initially deferred",
            "create table allowed_codes (code text primary key)",
            "insert into allowed_codes select 'C00' || i from generate_series(1, 8) i where i <> 4",
            "alter table sales_customer add constraint customer_code_allowed foreign key (code) references allowed_codes (code) " +
                "deferrable initially deferred",
            "create function refuse_customer() returns trigger language plpgsql as " +
                "\$\$ begin if new.code = 'C006' then raise exception 'refused'; end if; return null; end \$\$",
            "create constraint trigger customer_checked after insert on sales_customer deferrable initially deferred " +
                "for each row execute function refuse_customer()",
        )
        val clients = clients(8)
        clients[1]["last"] = clients[0]["last"]
        write("clients", clients)
        write("bills", emptyList())

        val result = run(host)

        assertThat(result.rejected.map { "${it.legacyId} ${it.code}" }.sorted())
            .containsExactly(
                "oldshop:clients:2 Eolent.Validation.Duplicate",
                "oldshop:clients:4 Eolent.Validation.Invalid",
                "oldshop:clients:6 Eolent.Validation.Invalid",
            )
        assertThat(listOf(host.count("sales_customer"), host.count("eolent_load_map"))).containsExactly(5, 5)
    }

    @Test
    fun `a run reads the old database with joins and conditions and rejects what it cannot read truthfully`() {
        val old = oldDatabase()
        val host = host()

        val result = run(host, mapping = OLD_MAPPING, source = JdbcLoadSource.of(url(old)))

        val unreadable = if (LoadDatabase.isMySql) "issuedOn" else "total"
        assertThat(result.rejected.map { "${it.entity} ${it.legacyId} ${it.field ?: "-"} ${it.code}" }.sorted())
            .containsExactly(
                "Sales.Customer oldshop:clients:2 - Eolent.Validation.Duplicate",
                "Sales.Invoice oldshop:bills:4 $unreadable Eolent.Validation.Invalid",
            )
        // Two rows of the joined table for client 2; bill 3 is left out.
        assertThat(result.entries[0].let { listOf(it.read, it.created, it.rejected) }).containsExactly(7, 5, 2)
        assertThat(result.entries[1].let { listOf(it.read, it.created, it.leftOut, it.rejected) }).containsExactly(4, 2, 1, 1)
        assertThat(result.sourceUserCanWrite).isTrue()
        assertThat(host.customers().single { it.code == "C1" }.note).isEqualTo("first note")
        assertThat(host.invoices().single { it.number == "INV-1" }.paidAt).isEqualTo(Instant.parse("2024-03-06T13:00:00Z"))
    }

    @Test
    fun `a JSON field is loaded from columns of the JSON types`() {
        val old = oldDatabase()
        // PostgreSQL has two types for JSON, MySQL one.
        val other = if (LoadDatabase.isMySql) "json" else "jsonb"
        execute(
            old,
            "alter table clients add data $other",
            "alter table clients add extra json",
            """update clients set data = '{"colour": "red", "sizes": [1, 2], "note": null}' where id = 1""",
            "update clients set data = '[1]' where id = 3",
            """update clients set extra = '{ "colour" : "blue" }' where id = 4""",
        )
        val host = host()
        val name = """"name": { "join": ["first", "last"] },"""
        val mapping = OLD_MAPPING.replace(name, """$name "profile": { "first": ["data", "extra"] },""")

        val result = run(host, mapping = mapping, source = JdbcLoadSource.of(url(old)))

        assertThat(result.rejected.map { "${it.legacyId} ${it.field} ${it.code}" })
            .contains("oldshop:clients:3 profile Eolent.Validation.Invalid")
        val stored = host.customers().associate { it.code to it.profile }
        assertThat(stored["C1"]).isEqualTo(JsonField.parse("""{"colour":"red","sizes":[1,2],"note":null}"""))
        assertThat(stored["C4"]).isEqualTo(JsonField.parse("""{"colour":"blue"}"""))
        assertThat(stored["C5"]).isNull()
    }

    @Test
    fun `the whole run reads one snapshot`() {
        val old = oldDatabase()
        val host = host()
        var changed = false
        host.switches.before = {
            // While the customers are loaded, the old application goes on writing.
            if (!changed) {
                changed = true
                execute(
                    old,
                    "insert into bills (id, client_id, no, net, tax, issued, state) values (9, 1, 'INV-9', 1, 0, '2024-03-05', 'I')",
                )
            }
        }

        val result = run(host, mapping = OLD_MAPPING, source = JdbcLoadSource.of(url(old)))

        assertThat(changed).isTrue()
        assertThat(result.entries[1].read).isEqualTo(4)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            // PostgreSQL takes a writing WITH only at the top of a statement, and the query is read as a part of one.
            "WITH gone AS (DELETE FROM clients RETURNING *) SELECT * FROM gone|0A000",
            // The transaction cannot be made writable once it has read.
            "SELECT id, code, first, last, set_config('transaction_read_only', 'off', true) AS x FROM clients|25001",
        ],
    )
    fun `a query that writes is refused`(
        query: String,
        state: String,
    ) {
        // MySQL has no statement that reads and writes, but a function: the next case.
        assumeFalse(LoadDatabase.isMySql)
        val old = oldDatabase()
        val host = host()

        assertThatThrownBy { run(host, mapping = withQuery(query), source = JdbcLoadSource.of(url(old))) }
            .isInstanceOf(LoadFailedException::class.java)
            .hasMessageContaining(state)
        assertThat(clientsIn(old)).isEqualTo(6)
    }

    @Test
    fun `a function that writes is refused by the read only transaction`() {
        val old = oldDatabase()
        execute(
            old,
            if (LoadDatabase.isMySql) {
                "create function purge_clients() returns int deterministic modifies sql data begin delete from clients; return 1; end"
            } else {
                "create function purge_clients() returns int language sql as 'delete from clients; select 1'"
            },
        )
        val host = host()

        val mapping = withQuery("SELECT id, code, first, last, purge_clients() AS x FROM clients")

        assertThatThrownBy { run(host, mapping = mapping, source = JdbcLoadSource.of(url(old))) }
            .isInstanceOf(LoadFailedException::class.java)
            .hasMessageContaining("25006")
        assertThat(clientsIn(old)).isEqualTo(6)
    }

    @ParameterizedTest
    // Two statements, a text that does not begin like a query.
    @ValueSource(strings = ["SELECT * FROM clients; DELETE FROM clients", "DELETE FROM clients"])
    fun `a mapping whose query is not one read is refused`(query: String) {
        assertThatThrownBy { LoadMapping.parse(withQuery(query)) }.isInstanceOf(LoadRefusedException::class.java)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        value = [
            """"code": { "column": "code" }|"code": { "column": "password_hash" }""",
            """"number": { "column": "no" }|"number": { "column": "api_key" }""",
            """"from": "clients",|"from": "clients", "query": "SELECT * FROM clients",""",
        ],
    )
    fun `a secret column is never read`(
        part: String,
        replacement: String,
    ) {
        val old = oldDatabase()
        val host = host()

        assertThatThrownBy { run(host, mapping = OLD_MAPPING.replace(part, replacement), source = JdbcLoadSource.of(url(old))) }
            .isInstanceOf(LoadRefusedException::class.java)
            .satisfies({ assertThat(it.message).doesNotContain("SECRET-HASH") })
        assertThat(host.state()).isEmpty()
    }

    @Test
    fun `neither the connection string nor a message of the database is in a failure`() {
        val old = "${LoadDatabase.create()}?user=${LoadDatabase.user}&password=wrong-SECRET-password"
        val host = host()

        assertThatThrownBy { run(host, mapping = OLD_MAPPING, source = JdbcLoadSource.of(old)) }
            .isInstanceOf(LoadFailedException::class.java)
            .hasNoCause()
            .satisfies({ assertThat(it.stackTraceToString()).doesNotContain("SECRET", "${LoadDatabase.user}@", "jdbc:") })
    }
}
