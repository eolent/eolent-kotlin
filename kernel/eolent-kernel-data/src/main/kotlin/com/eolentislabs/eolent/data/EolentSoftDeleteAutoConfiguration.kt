package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.DeletedRecords
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.VersionedRecord
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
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

    /** The deleted records, for the operations over many records (hub `spec/many-rows.md`). */
    @Bean
    @ConditionalOnMissingBean(DeletedRecords::class)
    public fun eolentDeletedRecords(
        entityManagerFactory: EntityManagerFactory,
        unitOfWork: ObjectProvider<UnitOfWork>,
        targets: ObjectProvider<SoftDeleteTarget<*>>,
    ): JpaDeletedRecords =
        JpaDeletedRecords(
            SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory),
            { unitOfWork.getObject() },
            { targets.orderedStream().toList() },
        )

    /** Fails the start when the targets and the manifests disagree about which entities soft-delete. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSoftDeleteTargetCheck(
        targets: ObjectProvider<SoftDeleteTarget<*>>,
        modules: ObjectProvider<ModuleSet>,
    ): SoftDeleteTargetCheck {
        val set = modules.ifAvailable
        val declared = targets.orderedStream().toList()
        if (set != null) {
            val problems = mutableListOf<String>()
            for (target in declared) {
                val entity = set.find(target.module)?.entities?.find { it.name == target.entity }
                when {
                    entity == null -> {
                        problems +=
                            "a soft delete target names \"${target.module}\".\"${target.entity}\", which no manifest declares"
                    }

                    !entity.softDelete -> {
                        problems +=
                            "${target.module}.${target.entity} has a soft delete target but its manifest does not set softDelete"
                    }

                    entity.bulk && !VersionedRecord::class.java.isAssignableFrom(target.type) -> {
                        problems +=
                            "${target.module}.${target.entity} sets bulk, so ${target.type.simpleName} must implement VersionedRecord: " +
                            "a delete and a restore move the record's version"
                    }
                }
            }
            val named = declared.map { it.module to it.entity }.toSet()
            for (manifest in set.manifests) {
                for (entity in manifest.entities.filter { it.softDelete && (manifest.name to it.name) !in named }) {
                    problems += "${manifest.name}.${entity.name} sets softDelete but has no SoftDeleteTarget bean"
                }
            }
            check(problems.isEmpty()) { "Soft delete is declared inconsistently: " + problems.joinToString("; ") }
        } else if (declared.isNotEmpty()) {
            System.getLogger(SoftDeleteTargetCheck::class.java.name).log(
                System.Logger.Level.WARNING,
                "Soft delete targets are declared but no modules are loaded, so they are not checked against the manifests.",
            )
        }
        return SoftDeleteTargetCheck
    }

    /** The purge of expired deleted rows, for the job `Jobs.SoftDelete.Purge`. */
    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList") // What the purge needs: the targets, the unit of work, the tenants and the period.
    public fun eolentSoftDeletePurger(
        targets: ObjectProvider<SoftDeleteTarget<*>>,
        unitOfWork: UnitOfWork,
        entityManagerFactory: EntityManagerFactory,
        operations: SoftDeleteOperations,
        activeTenants: ObjectProvider<ActiveTenantList>,
        tenancy: ObjectProvider<TenancyOptions>,
        retention: ObjectProvider<SoftDeleteRetention>,
        clock: ObjectProvider<Clock>,
    ): SoftDeletePurger =
        SoftDeletePurger(
            targets.orderedStream().toList(),
            unitOfWork,
            entityManagerFactory,
            SharedEntityManagerCreator.createSharedEntityManager(entityManagerFactory),
            operations,
            {
                val options = tenancy.ifAvailable
                if (options?.isSingle == true) {
                    listOfNotNull(options.builtInTenantId)
                } else {
                    checkNotNull(activeTenants.ifAvailable) {
                        "The purge of deleted records in a multi deployment needs the tenants module (an ActiveTenantList bean)."
                    }.listActive()
                }
            },
            SoftDeleteRetention { retention.getIfAvailable { SoftDeleteRetention.DEFAULT }.days() },
            clock.getIfAvailable { Clock.systemUTC() },
        )
}

/** The marker bean of the check of the soft delete targets against the manifests. */
public object SoftDeleteTargetCheck
