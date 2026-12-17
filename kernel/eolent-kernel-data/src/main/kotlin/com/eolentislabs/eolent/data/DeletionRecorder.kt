package com.eolentislabs.eolent.data

import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.event.service.spi.EventListenerRegistry
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.PostDeleteEvent
import org.hibernate.event.spi.PostDeleteEventListener
import org.hibernate.persister.entity.EntityPersister

/**
 * Remembers the entities whose delete Hibernate executed while a unit of work runs. An entity that is removed and then
 * flushed (an auto-flush before a query, or an explicit flush) leaves the persistence context, so reading the context
 * afterwards would not see it; this listener sees it at the moment its row is deleted. [JpaUnitOfWork] merges both.
 */
internal object DeletionRecorder : PostDeleteEventListener {
    private val current = ThreadLocal<MutableList<Any>?>()
    private val installed =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
        )

    /** Starts recording on this thread; the unit of work's attempt calls it first and [stop] last. */
    fun start(): MutableList<Any> = mutableListOf<Any>().also { current.set(it) }

    fun stop() = current.remove()

    /** Listens to every session of [factory] once: installing again does nothing. */
    fun install(factory: SessionFactoryImplementor) {
        if (!installed.add(factory)) return
        factory.serviceRegistry
            .getService(
                EventListenerRegistry::class.java,
            )!!
            .getEventListenerGroup(EventType.POST_DELETE)
            .appendListener(this)
    }

    override fun onPostDelete(event: PostDeleteEvent) {
        current.get()?.add(event.entity)
    }

    override fun requiresPostCommitHandling(persister: EntityPersister): Boolean = false
}
