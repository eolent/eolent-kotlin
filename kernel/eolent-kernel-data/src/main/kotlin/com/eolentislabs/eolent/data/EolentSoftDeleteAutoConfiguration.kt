package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.AuditTrail
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import java.time.Clock

/** Soft delete (hub ADR 0039) on the application's Hibernate: the listener that turns a delete into the flag, and restore and purge. */
@AutoConfiguration(after = [HibernateJpaAutoConfiguration::class])
@ConditionalOnBean(EntityManagerFactory::class)
public class EolentSoftDeleteAutoConfiguration {
    /**
     * Turns the delete of a soft-deletable entity into the flag (hub ADR 0039): installs [SoftDeleteListener] on the
     * session factory when the context starts. The retention is read at each delete (`0` removes the row at once).
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSoftDelete(
        entityManagerFactory: EntityManagerFactory,
        retention: ObjectProvider<SoftDeleteRetention>,
        clock: ObjectProvider<Clock>,
    ): SoftDeleteInstalled {
        SoftDeleteListener.install(
            entityManagerFactory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor::class.java),
            SoftDeleteRetention { retention.getIfAvailable { SoftDeleteRetention.DEFAULT }.days() },
            clock.getIfAvailable { Clock.systemUTC() },
        )
        return SoftDeleteInstalled
    }

    /** Restore and purge of the soft-deletable entities, for the unit of work of the caller. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSoftDeleteOperations(
        entityManagerFactory: EntityManagerFactory,
        audit: ObjectProvider<AuditTrail>,
    ): SoftDeleteOperations =
        SoftDeleteOperations(SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory), audit.ifAvailable)
}
