package com.eolentislabs.eolent.cli.db

/**
 * Readable names for tables and columns, the same as eolent-dotnet's `db import` makes, so that one report can be read
 * by both. Abbreviations are kept as they are and listed for the owner to confirm. Letters change case one by one, as
 * .NET's invariant culture does.
 */
internal object Naming {
    private val TABLE_PREFIXES = listOf("tbl_", "tb_", "t_")

    private val ABBREVIATIONS =
        setOf(
            "qty",
            "qtd",
            "amt",
            "nr",
            "num",
            "dt",
            "desc",
            "addr",
            "cnt",
            "cd",
            "cod",
            "vl",
            "vlr",
            "val",
            "ref",
            "tel",
            "obs",
            "acc",
            "cust",
            "prod",
            "cat",
            "inv",
            "ord",
            "usr",
            "grp",
            "org",
            "ie",
            "uf",
        )

    private val WORD = Regex("[A-Z]+(?![a-z])|[A-Z]?[a-z]+|[0-9]+|[^\\x00-\\x7F]+")

    private const val VOWELS = "aeiou"
    private const val SHORTEST_IES = 5
    private const val SHORTEST_S = 3

    /** The words of a name in snake, kebab, camel or Pascal case, lower case. */
    fun words(name: String): List<String> = WORD.findAll(name).map { lower(it.value) }.toList()

    private fun lower(text: String) = String(CharArray(text.length) { text[it].lowercaseChar() })

    fun needsConfirmation(name: String): Boolean =
        words(name).any { word ->
            word in ABBREVIATIONS ||
                (word.length > 1 && word != "id" && word.all { it in 'a'..'z' } && word.none { it in "${VOWELS}y" })
        }

    fun pascal(words: List<String>): String {
        val text = words.joinToString("") { it[0].uppercaseChar() + it.substring(1) }
        return if (text.isEmpty() || !text[0].isLetter()) "X$text" else text
    }

    fun camel(words: List<String>): String = pascal(words).let { it[0].lowercaseChar() + it.substring(1) }

    fun singular(word: String): String =
        when {
            word.endsWith("ies") && word.length >= SHORTEST_IES -> {
                word.dropLast("ies".length) + "y"
            }

            listOf("sses", "xes", "ches", "shes").any(word::endsWith) -> {
                word.dropLast("es".length)
            }

            // "statuses" and "buses" are of a word in -us; "warehouses" and "causes" of one in -use.
            word.endsWith("uses") && !word.endsWith("ouses") && !word.endsWith("auses") -> {
                word.dropLast("es".length)
            }

            word.length >= SHORTEST_S && word.endsWith('s') && listOf("ss", "us", "is").none(word::endsWith) -> {
                word.dropLast(1)
            }

            else -> {
                word
            }
        }

    /** The plural of an entity's name where none is given; eolent-dotnet's command has the same rule. */
    fun plural(name: String): String =
        when {
            name.length > 1 && name.endsWith('y') && name[name.length - 2] !in VOWELS -> name.dropLast(1) + "ies"

            // Quiz: Quizzes, but Waltz: Waltzes.
            name.length > 1 && name.endsWith('z') && name[name.length - 2] in VOWELS -> name + "zes"

            listOf("s", "x", "z", "ch", "sh").any(name::endsWith) -> name + "es"

            else -> name + "s"
        }

    /**
     * The entity name of a table: without a common [prefix] (or the Django app label, with its underscore), and
     * singular unless the name is singular already (a Django model).
     */
    fun entity(
        table: String,
        prefix: String?,
        singular: Boolean,
    ): String {
        var name = table
        (TABLE_PREFIXES + prefix).forEach { known ->
            if (known != null && name.length > known.length &&
                name.startsWith(known, ignoreCase = true)
            ) {
                name = name.substring(known.length)
            }
        }
        val words = words(name).toMutableList()
        if (singular && words.isNotEmpty()) words[words.lastIndex] = singular(words.last())
        return pascal(words)
    }

    /** A prefix such as `shop_` that every name starts with; null when there is none, or too few names. */
    fun commonPrefix(
        names: List<String>,
        atLeast: Int,
    ): String? {
        if (names.size < atLeast) return null
        val at = names[0].indexOf('_')
        if (at <= 0) return null
        val prefix = names[0].substring(0, at + 1)
        return prefix.takeIf { names.all { it.length > prefix.length && it.startsWith(prefix, ignoreCase = true) } }
    }

    /** The property of a column in the API; one that holds the key of another record ([reference]) ends in `Id`. */
    fun property(
        column: String,
        prefix: String?,
        reference: Boolean,
    ): String {
        val words = words(if (prefix != null && column.length > prefix.length) column.substring(prefix.length) else column).toMutableList()
        if (reference) {
            // Django writes a field named pessoa_id as the column pessoa_id_id.
            while (words.size > 1 && words.last() == "id") words.removeAt(words.lastIndex)
            words += "id"
        }
        return if (words.isEmpty()) "value" else camel(words)
    }
}

/** Column names that say a column holds personal data, a secret, or who did something. */
internal object Sensitive {
    private val SECRET_PARTS =
        listOf("password", "passwd", "secret", "token", "apikey", "api_key", "privatekey", "private_key", "credential")
    private val SECRET_WORDS = setOf("pwd", "salt", "hash", "pin", "cvv", "cvc", "senha")
    private val PERSONAL_PARTS =
        listOf("name", "nome", "mail", "addr", "endereco", "phone", "birth", "ssn", "cpf", "cnpj", "iban", "passport", "licen")
    private val PERSONAL_WORDS =
        setOf(
            "tel",
            "fax",
            "street",
            "city",
            "zip",
            "cep",
            "note",
            "notes",
            "comment",
            "text",
            "description",
            "descricao",
            "desc",
            "obs",
            "observation",
            "contact",
            "login",
            "user",
            "first",
            "last",
            "surname",
            "account",
            "initials",
            "person",
            "number",
            "no",
        )

    // Who did something, or whose it is: such a column holds persons, often as initials that look like codes. A name that
    // only suggests it is held back too.
    private val ACTOR_PARTS =
        listOf(
            "owner",
            "assign",
            "agent",
            "author",
            "creator",
            "operator",
            "approver",
            "reviewer",
            "manager",
            "responsible",
            "salesrep",
            "salesman",
            "salesperson",
            "employee",
            "technician",
            "autor",
            "responsavel",
            "vendedor",
            "usuario",
        )
    private val ACTOR_WORDS =
        setOf(
            "by",
            "who",
            "whom",
            "rep",
            "staff",
            "member",
            "editor",
            "handler",
            "seller",
            "buyer",
            "clerk",
            "cashier",
            "supervisor",
            "requester",
            "requestor",
            "reporter",
            "submitter",
            "signer",
            "inspector",
            "auditor",
            "driver",
            "teacher",
            "doctor",
            "nurse",
            "consultant",
            "advisor",
            "adviser",
            "broker",
            "worker",
        )

    fun looksSecret(column: String): Boolean {
        val lower = column.lowercase()
        return SECRET_PARTS.any { it in lower } || Naming.words(column).any { it in SECRET_WORDS || it.endsWith("hash") }
    }

    fun looksPersonalOrSecret(column: String): Boolean {
        val lower = column.lowercase()
        val words = Naming.words(column)
        return looksSecret(column) || (PERSONAL_PARTS + ACTOR_PARTS).any { it in lower } ||
            // "createdby" is one word.
            words.any { it in PERSONAL_WORDS || it in ACTOR_WORDS || it.endsWith("by") }
    }
}
