package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.DepartmentOwnedEntity
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteViews
import com.eolentislabs.eolent.kernel.lines.RecordLine
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.loading.SavedRecord
import jakarta.persistence.EntityManager
import org.hibernate.Session
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.event.service.spi.EventListenerRegistry
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.PostInsertEvent
import org.hibernate.event.spi.PostInsertEventListener
import org.hibernate.event.spi.PostUpdateEvent
import org.hibernate.event.spi.PostUpdateEventListener
import org.hibernate.event.spi.PreDeleteEvent
import org.hibernate.event.spi.PreDeleteEventListener
import org.hibernate.event.spi.PreInsertEvent
import org.hibernate.event.spi.PreInsertEventListener
import org.hibernate.event.spi.PreUpdateEvent
import org.hibernate.event.spi.PreUpdateEventListener
import org.hibernate.jdbc.ReturningWork
import org.hibernate.metamodel.mapping.AttributeMapping
import org.hibernate.metamodel.mapping.EmbeddableValuedModelPart
import org.hibernate.metamodel.mapping.SelectableMapping
import org.hibernate.persister.entity.AbstractEntityPersister
import org.hibernate.persister.entity.EntityPersister
import java.math.BigDecimal
import java.sql.Connection
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import kotlin.reflect.KClass

/** A record as the load sees it. */
internal class RecordState(
    /**
     * The value of the entity's `@Version`, or for a line, which has none, the fingerprint of its stored values
     * ([LoadLineFingerprint]); null for another entity without one, which no load ever writes again.
     */
    val version: String?,
    val deleted: Boolean,
    /** An owned record that has neither an owner nor a department. */
    val unowned: Boolean,
)

/** What the load asks the application's data model and records. */
@Suppress("TooManyFunctions") // Each reads the records another way.
internal class LoadRecords(
    private val em: EntityManager,
) {
    private val factory: SessionFactoryImplementor
        get() = em.entityManagerFactory.unwrap(SessionFactoryImplementor::class.java)

    private fun persister(type: KClass<*>): EntityPersister? = factory.mappingMetamodel.findEntityDescriptor(type.java)

    /** Whether the data model has the entity [type] with a UUID as its id. */
    fun hasUuidKey(type: KClass<*>): Boolean = persister(type)?.identifierType?.returnedClass == UUID::class.java

    /** The decimal places of the column of [property], when the entity fixes them. */
    fun scale(
        type: KClass<*>,
        property: String,
    ): Int? {
        val column = persister(type)?.findAttributeMapping(property) as? SelectableMapping ?: return null
        return column.scale.takeIf { column.precision != null }
    }

    fun has(
        type: KClass<*>,
        property: String,
    ): Boolean = persister(type)?.findAttributeMapping(property) != null

    /** The value of [property] of every record, the deleted ones included. Call it inside a unit of work. */
    fun values(
        type: KClass<*>,
        property: String,
        row: (UUID, Any) -> Unit,
    ) {
        val id = checkNotNull(persister(type)).identifierPropertyName
        val entity = factory.jpaMetamodel.entity(type.java).name
        var after: UUID? = null
        while (true) {
            val page =
                SoftDeleteViews.including(em) {
                    // The names are of the data model, never of the mapping's text.
                    val next = if (after == null) "" else " and e.$id > :after"
                    val query =
                        em.createQuery(
                            "select e.$id, e.$property from $entity e where e.$property is not null$next order by e.$id",
                            Array<Any?>::class.java,
                        )
                    after?.let { query.setParameter("after", it) }
                    query.setMaxResults(PAGE).resultList
                }
            page.forEach { found -> found[1]?.let { row(found[0] as UUID, it) } }
            if (page.size < PAGE) return
            after = page.last()[0] as UUID
        }
    }

    /** The class of the values of [property]. */
    fun propertyType(
        type: KClass<*>,
        property: String,
    ): Class<*> =
        factory.jpaMetamodel
            .entity(type.java)
            .getAttribute(property)
            .javaType

    /** The unique indexes of the table of [type]. */
    fun uniques(type: KClass<*>): TableUniques {
        val persister = persister(type) as? AbstractEntityPersister ?: return TableUniques(emptyList(), emptySet(), emptySet(), emptySet())
        val read = ReturningWork { connection: Connection -> LoadIndexes.read(persister, connection) }
        return em.unwrap(Session::class.java).doReturningWork(read)
    }

    /** The values of [properties] of every record that holds all of them, with [withDeleted] the deleted ones too. */
    fun holders(
        type: KClass<*>,
        properties: List<String>,
        withDeleted: Boolean,
        row: (UUID, List<Any>) -> Unit,
    ) {
        val id = checkNotNull(persister(type)).identifierPropertyName
        val entity = factory.jpaMetamodel.entity(type.java).name
        // The names are of the data model, never of the mapping's text.
        val selected = properties.joinToString { "e.$it" }
        val present = properties.joinToString(" and ") { "e.$it is not null" }
        var after: UUID? = null
        while (true) {
            fun read(): List<Array<Any?>> {
                val next = if (after == null) "" else " and e.$id > :after"
                val query =
                    em.createQuery(
                        "select e.$id, $selected from $entity e where $present$next order by e.$id",
                        Array<Any?>::class.java,
                    )
                after?.let { query.setParameter("after", it) }
                return query.setMaxResults(PAGE).resultList
            }
            val page = if (withDeleted) SoftDeleteViews.including(em) { read() } else read()
            page.forEach { found -> row(found[0] as UUID, found.drop(1).map { it!! }) }
            if (page.size < PAGE) return
            after = page.last()[0] as UUID
        }
    }

    /**
     * Every record of the tenant that is not deleted, a page at a time: the answer of one query is held in memory, and a
     * load has as many records as the old system had rows. The session is cleared after each page, so call it inside a
     * unit of work that only reads.
     */
    fun pages(
        type: KClass<*>,
        size: Int = PAGE,
        page: (List<Pair<UUID, Any>>) -> Unit,
    ) {
        val id = checkNotNull(persister(type)).identifierPropertyName
        val entity = factory.jpaMetamodel.entity(type.java).name
        var after: UUID? = null
        while (true) {
            val next = if (after == null) "" else " where e.$id > :after"
            val query = em.createQuery("select e from $entity e$next order by e.$id", Any::class.java)
            after?.let { query.setParameter("after", it) }
            val records = query.setMaxResults(size).resultList
            if (records.isEmpty()) return
            val found = records.map { (factory.persistenceUnitUtil.getIdentifier(it) as UUID) to it }
            page(found)
            em.clear()
            if (records.size < size) return
            after = found.last().first
        }
    }

    /** The records with these ids that are not deleted. Call it inside a unit of work. */
    fun live(
        type: KClass<*>,
        ids: Collection<UUID>,
    ): Map<UUID, Any> {
        val key = checkNotNull(persister(type)).identifierPropertyName
        val entity = factory.jpaMetamodel.entity(type.java).name
        return ids
            .distinct()
            .chunked(IDS)
            .flatMap { wanted ->
                em
                    .createQuery("select e from $entity e where e.$key in :ids", Any::class.java)
                    .setParameter("ids", wanted)
                    .resultList
            }.associateBy { factory.persistenceUnitUtil.getIdentifier(it) as UUID }
    }

    /** The records with these ids, the deleted ones included. Call it inside a unit of work. */
    fun read(
        type: KClass<*>,
        ids: Collection<UUID>,
    ): Map<UUID, RecordState> {
        val persister = checkNotNull(persister(type))
        val key = persister.identifierPropertyName
        val entity = factory.jpaMetamodel.entity(type.java).name
        return ids
            .distinct()
            .chunked(IDS)
            // A query, unlike a find, lets Hibernate flush what is pending of this entity first. A create or update
            // flushes in its own unit of work, so nothing is; what were, the commit of the item would flush as well.
            .flatMap { wanted ->
                SoftDeleteViews.including(em) {
                    em
                        .createQuery("select e from $entity e where e.$key in :ids", Any::class.java)
                        .setParameter("ids", wanted)
                        .resultList
                }
            }.associate { row ->
                (factory.persistenceUnitUtil.getIdentifier(row) as UUID) to
                    RecordState(
                        version =
                            when {
                                row is RecordLine -> {
                                    LoadLineFingerprint.of(persister, row, factory.persistenceUnitUtil::getIdentifier)
                                }

                                persister.isVersioned -> {
                                    persister.getVersion(row)?.toString()
                                }

                                else -> {
                                    null
                                }
                            },
                        deleted = (row as? SoftDeletable)?.deletion?.isDeleted == true,
                        unowned = isUnowned(row),
                    )
            }
    }

    /** Makes sessions of this application tell a load what they write: see [Listener]. */
    fun listen() {
        val factory = factory
        if (!installed.add(factory)) return
        val registry = checkNotNull(factory.serviceRegistry.getService(EventListenerRegistry::class.java))
        registry.getEventListenerGroup(EventType.PRE_INSERT).appendListener(Listener)
        registry.getEventListenerGroup(EventType.PRE_UPDATE).appendListener(Listener)
        registry.getEventListenerGroup(EventType.POST_INSERT).appendListener(Listener)
        registry.getEventListenerGroup(EventType.POST_UPDATE).appendListener(Listener)
        registry.getEventListenerGroup(EventType.PRE_DELETE).appendListener(Listener)
    }

    // Inside a load only: a number with more decimal places than its column keeps would be rounded by the database
    // without a word, and the version of a record that a write changed is noted for the load map.
    private object Listener :
        PreInsertEventListener,
        PostInsertEventListener,
        PreUpdateEventListener,
        PostUpdateEventListener,
        PreDeleteEventListener {
        override fun onPostInsert(event: PostInsertEvent) {
            val scope = LoadScope.current ?: return
            val id = event.id as? UUID ?: return
            val persister = event.persister
            val version = if (persister.isVersioned) persister.getVersion(event.entity)?.toString() else null
            scope.inserted(id, SavedRecord(event.entity.javaClass, version, isUnowned(event.entity)))
        }

        // The version a record had when it was deleted: a change made since the load looked stays visible.
        override fun onPreDelete(event: PreDeleteEvent): Boolean {
            val scope = LoadScope.current ?: return false
            val id = event.id as? UUID ?: return false
            if (event.persister.isVersioned) {
                event.persister
                    .getVersion(event.entity)
                    ?.toString()
                    ?.let { scope.change(id, it, it) }
            }
            return false
        }

        override fun onPreInsert(event: PreInsertEvent): Boolean {
            if (LoadScope.isActive) checkPlaces(event.persister, event.state)
            return false
        }

        override fun onPreUpdate(event: PreUpdateEvent): Boolean {
            if (LoadScope.isActive) checkPlaces(event.persister, event.state)
            return false
        }

        override fun onPostUpdate(event: PostUpdateEvent) {
            val scope = LoadScope.current ?: return
            val id = event.id as? UUID ?: return
            // A create may give the record its owner after the insert: what was saved says it as it is now.
            scope.saved
                ?.takeIf { it.type == event.entity.javaClass }
                ?.let { scope.inserted(id, SavedRecord(it.type, it.version, isUnowned(event.entity))) }
            val version = event.persister.versionMapping ?: return
            val at = version.versionAttribute.stateArrayPosition
            val from = event.oldState?.get(at)?.toString() ?: return
            val to = event.state[at]?.toString() ?: return
            scope.change(id, from, to)
        }

        override fun requiresPostCommitHandling(persister: EntityPersister): Boolean = false

        private fun checkPlaces(
            persister: EntityPersister,
            state: Array<Any?>,
        ) {
            val attributes = persister.attributeMappings
            for (i in 0 until attributes.size()) {
                check(attributes.get(i), state[i], attributes.get(i).attributeName)
            }
        }

        private fun check(
            attribute: AttributeMapping,
            value: Any?,
            path: String,
        ) {
            if (value == null) return
            if (attribute is EmbeddableValuedModelPart) {
                val embeddable = attribute.embeddableTypeDescriptor
                val values = embeddable.getValues(value)
                for (i in 0 until embeddable.attributeMappings.size()) {
                    val inner = embeddable.attributeMappings.get(i)
                    check(inner, values[i], "$path/${inner.attributeName}")
                }
            } else if (value is BigDecimal) {
                val column = attribute as? SelectableMapping ?: return
                // Only a column whose entity says its places.
                val scale = column.scale.takeIf { column.precision != null } ?: return
                if (value.stripTrailingZeros().scale() > scale) throw LoadRowException(Codes.INVALID, path)
            }
        }
    }

    private companion object {
        fun isUnowned(row: Any): Boolean =
            (row is PersonOwnedEntity && row.ownerUserId == null) || (row is DepartmentOwnedEntity && row.departmentId == null)

        const val PAGE = 10_000
        const val IDS = 1000
        val installed: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
    }
}

/** Whether [type] holds the lines of a record (hub `spec/lines.md`). */
internal fun isLine(type: KClass<*>): Boolean = RecordLine::class.java.isAssignableFrom(type.java)
