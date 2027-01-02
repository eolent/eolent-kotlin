package com.eolentislabs.eolent.cli.db

/**
 * What the screens call the entities and fields of a report (`labels`): proposals from what is known, which the owner
 * corrects in one place. Nothing is translated: a name stays in the language of the database. eolent-dotnet has the same
 * rules.
 */
@Suppress("TooManyFunctions") // One set of rules, each small.
internal object ImportLabels {
    const val ENGLISH = "en"
    const val OTHER = "other"

    private const val MAX_LENGTH = 60
    private const val MAX_COMMENT = 30
    private const val MAX_COMMENT_WORDS = 4

    // Words that are written in capitals: abbreviations of names, of taxes and of standards.
    private val CAPITALS =
        (
            "id url sku vat iban ean cpf cnpj cep uf rg ncm cfop icms ipi pis eori ico dic gtin isbn"
        ).split(' ').toSet()

    // Words of table and column names that are not English. Two of them say that an English plural would be wrong; none of
    // them is translated.
    private val NOT_ENGLISH =
        (
            // Portuguese and Spanish
            "nome nombre codigo valor preco precio quantidade cantidad endereco direccion numero telefone telefono cidade " +
                "ciudad venda venta compra produto producto cliente fornecedor proveedor empresa descricao descripcion " +
                "criacao cadastro pedido fecha bairro estoque pagamento pago " +
                // German
                "kunde menge betrag datum anzahl rechnung artikel strasse bezeichnung " +
                // French
                "nom prix montant quantite adresse facture produit commande ville " +
                // Czech, Slovak, Polish
                "nazev jmeno cena pocet castka zakaznik faktura nazwa ilosc klient adresa " +
                // Italian, Dutch
                "prezzo quantita indirizzo naam prijs aantal klant"
        ).split(' ').toSet()

    private val IRREGULAR = mapOf("person" to "people", "child" to "children", "man" to "men", "woman" to "women")

    private const val SENTENCE = ".,:;=("

    /** The words of a name as a label: the first with a capital, abbreviations in capitals; null where there is no word. */
    fun words(
        name: String,
        dropId: Boolean = false,
    ): String? {
        val words = Naming.words(name).toMutableList()
        if (dropId && words.size > 1 && words.last() == "id") words.removeAt(words.lastIndex)
        if (words.isEmpty()) return null
        return capital(words.joinToString(" ") { if (it in CAPITALS) it.map(Char::uppercaseChar).joinToString("") else it })
    }

    /** Whether [label] can be written on a screen: one line of at most 60 characters that ends no text of the code. */
    fun isLabel(label: String): Boolean =
        label.length in 1..MAX_LENGTH && label.trim() == label && label.none { it.isISOControl() || it in "\"'`\\<>{}$" }

    /** `other` where two words of the names are plainly not English, or a name holds a letter that English does not have. */
    fun language(report: ImportReport): String {
        val names =
            report.tables
                .filter { it.decision == ImportReport.IMPORT }
                .flatMap { table -> listOf(table.table) + table.columns.map { it.column } }
        if (names.any { name -> name.any { it.isLetter() && it.code > Byte.MAX_VALUE } }) return OTHER
        val words = names.flatMap(Naming::words).map(Naming::singular).toSet()
        return if (words.count { it in NOT_ENGLISH } >= 2) OTHER else ENGLISH
    }

    /**
     * The plural that is proposed: in English the last word is made plural; in any other language the label itself, as no
     * plural is guessed.
     */
    fun many(
        one: String,
        language: String,
    ): String {
        if (language != ENGLISH) return one
        val at = one.lastIndexOf(' ') + 1
        val last = one.substring(at)
        // An abbreviation takes a small s.
        if (last.length > 1 && last.all(Char::isUpperCase)) return one + "s"
        val lower = last.lowercase()
        val many = IRREGULAR[lower] ?: Naming.plural(lower)
        return one.substring(0, at) + if (last.firstOrNull()?.isUpperCase() == true) capital(many) else many
    }

    /**
     * The proposals for a report, from its own names and from what the database and the description say: a name that the
     * description gives, else what the other application calls it (Django), else the column's short comment, else the
     * words of the name.
     */
    fun propose(
        report: ImportReport,
        schema: DbSchema,
        description: ImportDescription?,
        language: String? = null,
    ): ReportLabels {
        val said = if (language == ENGLISH || language == OTHER) language else language(report)
        val labels = ReportLabels(said)
        val tables = schema.tables.associateBy { it.name }
        val given = ReportGiven()

        for (entity in report.entities) {
            // The table that makes the entity what it is: its last required part, else the root.
            val own = entity.requiredParts.lastOrNull() ?: entity.root
            val label = entityLabel(entity, described(description, report, own), tables[own]?.verboseName, said)
            labels.entities[entity.name] = label
            val plain = entityLabel(entity, null, null, said)
            if (label.one != plain.one || label.many != plain.many) {
                given.entities[entity.name] = ReportEntityLabel(label.one, label.many)
            }
        }

        for (table in report.tables.filter { it.decision == ImportReport.IMPORT }) {
            proposeFields(table, described(description, report, table.table), tables[table.table], labels, given)
        }

        labels.given = given.takeIf { it.entities.isNotEmpty() || it.fields.isNotEmpty() }
        return labels
    }

    private fun described(
        description: ImportDescription?,
        report: ImportReport,
        table: String,
    ): TableDescription? = description?.tables?.let { it["${report.module}.$table"] ?: it[table] }

    private fun proposeFields(
        table: ReportTable,
        described: TableDescription?,
        found: DbTable?,
        labels: ReportLabels,
        given: ReportGiven,
    ) {
        for (column in table.columns) {
            val comment = found?.columns?.find { it.name == column.column }?.comment
            val label = fieldLabel(column, described, comment) ?: continue
            labels.fields[key(table.table, column.column)] = label
            if (label != fieldLabel(column, null, null)) given.fields[key(table.table, column.column)] = label
        }
    }

    private fun entityLabel(
        entity: ReportEntity,
        given: TableDescription?,
        verboseName: String?,
        language: String,
    ): ReportEntityLabel {
        val called = if (given?.entity == null) fit(verboseName?.let(::capital)) else null
        val one = fit(given?.label) ?: called ?: words(entity.name) ?: entity.name
        return ReportEntityLabel(one, fit(given?.pluralLabel) ?: fit(many(one, language)) ?: one)
    }

    private fun fieldLabel(
        column: ReportColumn,
        given: TableDescription?,
        comment: String?,
    ): String? {
        val property = column.property ?: return null
        return fit(given?.columns?.get(column.column)?.label)
            ?: short(comment)
            ?: words(property, column.use == "reference")
    }

    /** The labels of the names file for the tables of [report] that no screen can write, by table or `table.column`. */
    fun unfit(
        report: ImportReport,
        description: ImportDescription?,
    ): List<String> =
        report.tables.filter { it.decision == ImportReport.IMPORT }.flatMap { table ->
            val given = described(description, report, table.table) ?: return@flatMap emptyList<String>()
            val own = listOf(given.label, given.pluralLabel).map { table.table to it }
            val columns = given.columns.map { (name, column) -> key(table.table, name) to column.label }
            (own + columns)
                .filter { (_, label) -> label != null && fit(label) == null }
                .map { it.first }
                .distinct()
        }

    /** The key of a column's label in [ReportLabels.fields]. */
    fun key(
        table: String,
        column: String,
    ): String = "$table.$column"

    /**
     * The labels of a repeat: what the owner changed in the report before stays, what is still as it was proposed then is
     * proposed anew. What was proposed then is what the report notes as given by the names file or the database, else the
     * words of the names.
     */
    fun merge(
        previous: ImportReport,
        now: ImportReport,
        schema: DbSchema,
        description: ImportDescription?,
    ): ReportLabels {
        val before = previous.labels
        val wasLanguage = language(previous)
        val language = before?.language?.takeIf { it != wasLanguage }
        val proposed = propose(now, schema, description, language)
        if (before == null) return proposed

        val was = propose(previous, DbSchema(schema.kind, schema.serverVersion, schema.schema), null, before.language)
        before.given?.let {
            was.entities.putAll(it.entities)
            was.fields.putAll(it.fields)
        }

        for ((name, label) in before.entities) {
            val next = proposed.entities[name] ?: renamed(previous, now, before, name)?.let { proposed.entities[it] } ?: continue
            val said = ReportEntityLabel(typographic(label.one), typographic(label.many))
            follow(said, was.entities[name], next, before.language, proposed.language)
        }

        for ((key, label) in before.fields) {
            val said = typographic(label)
            if (key in proposed.fields && said != was.fields[key]) proposed.fields[key] = said
        }

        return proposed
    }

    // What the owner changed of [label], which was proposed as [usual], goes into [next].
    private fun follow(
        label: ReportEntityLabel,
        usual: ReportEntityLabel?,
        next: ReportEntityLabel,
        before: String,
        language: String,
    ) {
        val one = if (label.one != usual?.one) label.one else next.one
        // A plural that the owner left follows the one they changed.
        next.many =
            when {
                label.many != usual?.many && label.many != many(label.one, before) -> label.many
                one == next.one -> next.many
                else -> many(one, language)
            }
        next.one = one
    }

    // An entity that the owner renamed is found by its tables.
    private fun renamed(
        previous: ImportReport,
        now: ImportReport,
        before: ReportLabels,
        name: String,
    ): String? {
        val old = previous.entities.find { it.name == name } ?: return null
        val tables = old.allTables().sorted()
        return now.entities
            .find { it.root == old.root && it.allTables().sorted() == tables && it.name !in before.entities }
            ?.name
    }

    // The screens write a label into string literals, so an apostrophe is written as the typographic one.
    private fun typographic(label: String): String = label.replace('\'', '’')

    private fun fit(label: String?): String? = label?.trim()?.let(::typographic)?.takeIf(::isLabel)

    // A comment is a label only when it reads as one: short, no sentence.
    private fun short(comment: String?): String? =
        fit(comment)
            ?.takeIf { text ->
                text.length <= MAX_COMMENT && text.split(' ').size <= MAX_COMMENT_WORDS &&
                    text.none { it in SENTENCE } && text.any(Char::isLetter)
            }?.let(::capital)

    private fun capital(text: String): String = if (text.isEmpty()) text else text[0].uppercaseChar() + text.substring(1)
}
