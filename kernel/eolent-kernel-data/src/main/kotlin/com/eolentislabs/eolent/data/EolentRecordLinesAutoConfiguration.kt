package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.manifest.ManifestEntity
import com.eolentislabs.eolent.kernel.manifest.ManifestRecordAccess
import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import jakarta.persistence.EntityManagerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.context.annotation.Bean

/** The check of the lines classes of the persistence unit against the manifests (hub `spec/lines.md`). */
@AutoConfiguration(after = [HibernateJpaAutoConfiguration::class])
@ConditionalOnBean(EntityManagerFactory::class)
public class EolentRecordLinesAutoConfiguration {
    /** Fails the start when the lines classes and the `linesOf` of the manifests disagree. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordLinesCheck(
        entityManagerFactory: EntityManagerFactory,
        modules: ObjectProvider<ModuleSet>,
    ): RecordLinesCheck {
        val set = modules.ifAvailable ?: return RecordLinesCheck
        val types = entityManagerFactory.metamodel.entities.map { it.javaType }
        val problems = linesProblems(set, types)
        check(problems.isEmpty()) { "Lines are declared inconsistently: " + problems.joinToString("; ") }
        return RecordLinesCheck
    }
}

/** The marker bean of the check of the lines classes against the manifests. */
public object RecordLinesCheck

/** What is wrong between the entity classes [types] and the lines entities of [modules]. */
internal fun linesProblems(
    modules: ModuleSet,
    types: List<Class<*>>,
): List<String> {
    val problems = mutableListOf<String>()
    val mapped = mutableMapOf<Pair<String, String>, Class<*>>()
    for (type in types.filter { it.isAnnotationPresent(LinesOf::class.java) }) {
        val of = type.getAnnotation(LinesOf::class.java)
        val name = "${of.module}.${of.entity}"
        mapped.put(of.module to of.entity, type)?.let {
            problems += "$name is the manifest entity of two classes, ${it.simpleName} and ${type.simpleName}"
        }
        val manifest = modules.find(of.module)
        val entity = manifest?.entities?.find { it.name == of.entity }
        val parent = entity?.linesOf?.let { linesOf -> manifest.entities.find { "${manifest.pascalName}.${it.name}" == linesOf } }
        if (entity == null || parent == null) {
            problems +=
                "${type.simpleName} has @LinesOf for $name, " +
                if (entity == null) "which no manifest declares" else "whose manifest entity has no linesOf"
        } else {
            problems += differences(type, entity, TenantScopedEntity::class.java.isAssignableFrom(type))
            problems += differences(of.record.java, parent)
        }
    }
    for (manifest in modules.manifests) {
        for (entity in manifest.entities.filter { it.linesOf != null && (manifest.name to it.name) !in mapped }) {
            problems += "${manifest.name}.${entity.name} has linesOf but no entity class has @LinesOf for it"
        }
    }
    return problems
}

private fun differences(
    type: Class<*>,
    entity: ManifestEntity,
    tenantScoped: Boolean,
): List<String> =
    if (tenantScoped == (entity.tenancy == ManifestTenancy.TENANT_SCOPED)) {
        emptyList()
    } else {
        listOf("${type.simpleName} and the tenancy of ${entity.name} in the manifest disagree")
    }

// The class of the record against what the manifest says of it: its lines are shown as the class is filtered.
private fun differences(
    record: Class<*>,
    entity: ManifestEntity,
): List<String> =
    buildList {
        addAll(differences(record, entity, TenantScopedEntity::class.java.isAssignableFrom(record)))
        if (entity.softDelete != SoftDeletable::class.java.isAssignableFrom(record)) {
            add("${record.simpleName} is SoftDeletable exactly when ${entity.name} sets softDelete in the manifest")
        }
        val rule =
            when {
                PersonOwnedEntity::class.java.isAssignableFrom(record) -> ManifestRecordAccess.Rule.PERSON
                DepartmentOwnedEntity::class.java.isAssignableFrom(record) -> ManifestRecordAccess.Rule.DEPARTMENT
                else -> null
            }
        if (rule != entity.recordAccess?.rule) {
            add("${record.simpleName} and the recordAccess of ${entity.name} in the manifest disagree")
        }
    }
