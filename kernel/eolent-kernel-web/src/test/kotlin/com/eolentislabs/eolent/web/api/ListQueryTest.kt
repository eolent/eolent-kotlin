package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.persistence.ValueFilter
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ListQueryTest {
    @Suppress("unused")
    @EolentList(
        filters = [
            ListFilter("status"),
            ListFilter("createdAt", ListFilterType.DATE_TIME, range = true),
            ListFilter("ownerId", ListFilterType.UUID),
            ListFilter("actor.id", ListFilterType.UUID),
            ListFilter("count", ListFilterType.INTEGER),
        ],
        sortable = ["name", "createdAt"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    fun declared() = Unit

    @Suppress("unused")
    @EolentList(sortable = ["name"], defaultSort = "name")
    fun plain() = Unit

    private val spec = javaClass.getMethod("declared").getAnnotation(EolentList::class.java)
    private val plainSpec = javaClass.getMethod("plain").getAnnotation(EolentList::class.java)

    private fun parse(
        vararg parameters: Pair<String, String>,
        list: EolentList = spec,
    ) = ListQueryParser.parse(parameters.groupBy({ it.first }, { it.second }), list)

    private fun problems(
        vararg parameters: Pair<String, String>,
        list: EolentList = spec,
    ) = assertFailsWith<ValidationException> { parse(*parameters, list = list) }.items.map { it.code to it.location }

    private fun parameter(name: String) = ProblemLocation.Parameter(name)

    @Test
    fun `the defaults are a page of 50 in the declared order, without a total`() {
        val request = parse()
        assertEquals(50, request.limit)
        assertEquals(listOf(ListSort("createdAt", true)), request.sort)
        assertEquals(false, request.includeTotal)
    }

    @Suppress("unused")
    @EolentList(
        filters = [
            ListFilter("seats", ListFilterType.WHOLE_NUMBER, range = true),
            ListFilter("price", ListFilterType.NUMBER, range = true),
            ListFilter("due", ListFilterType.DATE, range = true),
        ],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    fun typed() = Unit

    @Test
    fun `a filter is read as the values and bounds of its type`() {
        val typed = javaClass.getMethod("typed").getAnnotation(EolentList::class.java)
        val request =
            parse(
                "filter[seats]" to "1,-2",
                "filter[price][gte]" to "10.50",
                "filter[price][lt]" to "20",
                "filter[due]" to "2026-12-01",
                list = typed,
            )
        assertEquals(ValueFilter(listOf(1, -2)), request.valueFilter<Int>("seats"))
        assertEquals(ValueFilter(gte = BigDecimal("10.50"), lt = BigDecimal("20")), request.valueFilter<BigDecimal>("price"))
        assertEquals(ValueFilter(listOf(LocalDate.parse("2026-12-01"))), request.valueFilter<LocalDate>("due"))
        assertEquals(null, parse(list = typed).valueFilter<Int>("seats"))
        for (bad in listOf("filter[seats]" to "3000000000", "filter[price]" to "1e3", "filter[due]" to "1.12.2026")) {
            assertEquals(listOf(PlatformErrors.Items.INVALID to parameter(bad.first)), problems(bad, list = typed), bad.second)
        }
    }

    @Test
    fun `a position too long for a cursor is a 400 for sort, and 500 characters of any script fit`() {
        val cursors = ListCursors(ListCursors.randomKey(), clock, Duration.ofHours(1))
        val request = parse()
        val tenant = UUID.randomUUID()
        val id = UUID.randomUUID().toString()
        listOf("\u00E9", "\u4E00", "\uD83D\uDE00").forEach { cursors.encode(listOf(it.repeat(500), id), request, tenant) }

        // A control character takes six bytes, and a text of an imported table has no bound.
        listOf("\u0001".repeat(500), "x".repeat(5000)).forEach {
            val refused = assertFailsWith<ValidationException> { cursors.encode(listOf(it, id), request, tenant) }
            assertEquals(listOf("sort"), refused.items.map { item -> (item.location as ProblemLocation.Parameter).name })
        }
    }

    @Test
    fun `a long search does not make a long cursor`() {
        val cursors = ListCursors(ListCursors.randomKey(), clock, Duration.ofHours(1))
        val request = parse("q" to "x".repeat(10_000))
        val tenant = UUID.randomUUID()
        val cursor = cursors.encode(listOf("2026-12-01T00:00:00Z"), request, tenant)
        assertTrue(cursor.length < 300, cursor)
        assertEquals(listOf("2026-12-01T00:00:00Z"), cursors.decode(cursor, request, tenant))
    }

    @Test
    fun `sort, limit, total, search and filters are read and typed`() {
        val owner = UUID.randomUUID()
        val request =
            parse(
                "limit" to "200",
                "sort" to "name,-createdAt",
                "includeTotal" to "true",
                "q" to "blue",
                "filter[status]" to "open,closed",
                "filter[createdAt][gte]" to "2026-12-01T00:00:00Z",
                "filter[ownerId]" to owner.toString(),
                "filter[actor.id]" to owner.toString(),
            )
        assertEquals(200, request.limit)
        assertEquals(listOf(ListSort("name", false), ListSort("createdAt", true)), request.sort)
        assertEquals(listOf<Any>("open", "closed"), request.equal["status"])
        assertEquals(listOf<Any>(owner), request.equal["ownerId"])
        assertEquals(listOf(ListRange("createdAt", "gte", Instant.parse("2026-12-01T00:00:00Z"))), request.ranges)
        assertEquals("blue", request.search)
        assertEquals(true, request.includeTotal)
    }

    @Test
    fun `every bad parameter is reported, and nothing undeclared is silently ignored`() {
        assertEquals(
            listOf(
                PlatformErrors.Items.OUT_OF_RANGE to parameter("limit"),
                PlatformErrors.Items.UNKNOWN_VALUE to parameter("sort"),
                PlatformErrors.Items.INVALID to parameter("includeTotal"),
                PlatformErrors.Items.UNKNOWN_VALUE to parameter("filter[passwordHash]"),
                PlatformErrors.Items.UNKNOWN_VALUE to parameter("filter[status][gte]"),
                PlatformErrors.Items.INVALID to parameter("filter[createdAt][lt]"),
                PlatformErrors.Items.INVALID to parameter("filter[ownerId]"),
            ),
            problems(
                "limit" to "201",
                "sort" to "passwordHash",
                "includeTotal" to "yes",
                "filter[passwordHash]" to "x",
                "filter[status][gte]" to "a",
                "filter[createdAt][lt]" to "yesterday",
                "filter[ownerId]" to "alpha",
            ),
        )
        assertEquals(listOf(PlatformErrors.Items.INVALID to parameter("limit")), problems("limit" to "ten"))
        assertEquals(listOf<Any>(-3L), parse("filter[count]" to "-3").equal["count"])
        assertEquals(listOf(PlatformErrors.Items.INVALID to parameter("filter[count]")), problems("filter[count]" to "+3"))
        assertEquals(listOf(PlatformErrors.Items.INVALID to parameter("filter[count]")), problems("filter[count]" to "\u0663"))
        assertEquals(
            listOf(PlatformErrors.Items.INVALID to parameter("limit")),
            problems("limit" to "\u0663"),
            "an Arabic-Indic three is not a limit",
        )
        assertEquals(listOf(PlatformErrors.Items.OUT_OF_RANGE to parameter("limit")), problems("limit" to "0"))
        assertEquals(listOf(PlatformErrors.Items.UNKNOWN_VALUE to parameter("sort")), problems("sort" to "name,name"))
        assertEquals(listOf(PlatformErrors.Items.UNKNOWN_VALUE to parameter("q")), problems("q" to "x", list = plainSpec))
        assertEquals(listOf(PlatformErrors.Items.UNKNOWN_VALUE to parameter("filter")), problems("filter" to "x"))
    }

    private var now = Instant.parse("2026-12-02T10:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        }

    private fun invalidCursor(block: () -> Unit) {
        val item = assertFailsWith<ValidationException> { block() }.items.single()
        assertEquals(PlatformErrors.Items.INVALID to parameter("cursor"), item.code to item.location)
    }

    @Test
    fun `a cursor is opaque, carries its position, and works only for its own request, tenant and time`() {
        val cursors = ListCursors(ListCursors.randomKey(), clock, Duration.ofHours(1))
        val tenant = UUID.randomUUID()
        val request = parse("sort" to "name", "filter[status]" to "open")
        val cursor = cursors.encode(listOf("Blue", "42"), request, tenant)
        assertTrue("Blue" !in cursor && "status" !in cursor, cursor)
        assertNotEquals(cursor, cursors.encode(listOf("Blue", "42"), request, tenant), "a cursor is encrypted with a new nonce each time")
        assertEquals(listOf("Blue", "42"), cursors.decode(cursor, request, tenant))
        assertEquals(listOf("Blue", "42"), cursors.decode(cursor, request.copy(limit = 10), tenant), "the page size may change")

        invalidCursor { cursors.decode(cursor, parse("sort" to "-name", "filter[status]" to "open"), tenant) }
        invalidCursor { cursors.decode(cursor, parse("sort" to "name"), tenant) }
        invalidCursor { cursors.decode(cursor, request, UUID.randomUUID()) }
        invalidCursor { cursors.decode(cursor.dropLast(2) + "AA", request, tenant) }
        invalidCursor { cursors.decode("not a cursor", request, tenant) }
        invalidCursor { ListCursors(ListCursors.randomKey(), clock).decode(cursor, request, tenant) }
        now += Duration.ofHours(2)
        invalidCursor { cursors.decode(cursor, request, tenant) }
    }

    @Test
    fun `scopes of different requests never collide, and a declaration is checked at startup`() {
        val joined = parse("filter[status]" to "a,b")
        val split = parse("filter[status]" to "a", "q" to "b")
        assertNotEquals(joined.cursorScope, split.cursorScope)
        assertNotEquals(parse("q" to "x|q:y").cursorScope, parse("q" to "x", "filter[status]" to "y").cursorScope)
        assertEquals(emptyList(), ListQueryParser.problems(spec))
        assertEquals(1, ListQueryParser.problems(badSpec).size)
    }

    @Suppress("unused")
    @EolentList(sortable = ["name"], defaultSort = "-createdAt")
    fun bad() = Unit

    private val badSpec = javaClass.getMethod("bad").getAnnotation(EolentList::class.java)
}
