package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.audit.PersonNames
import com.eolentislabs.eolent.kernel.audit.RecordHistoryReader
import com.eolentislabs.eolent.kernel.errors.DeclaredWarnings
import com.eolentislabs.eolent.kernel.errors.Warnings
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyStore
import com.eolentislabs.eolent.kernel.json.KotlinIsPropertyNames
import com.eolentislabs.eolent.kernel.lines.LineLimit
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.manifest.ManifestPermission
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.EolentProperties
import com.eolentislabs.eolent.web.ProblemWriter
import com.eolentislabs.eolent.web.openapi.EolentOpenApiCustomizer
import com.eolentislabs.eolent.web.openapi.EolentOperationCustomizer
import com.eolentislabs.eolent.web.openapi.KotlinRequiredProperties
import com.eolentislabs.eolent.web.security.EolentSecurityAutoConfiguration
import com.eolentislabs.eolent.web.security.OperationRegistry
import org.springdoc.core.providers.ObjectMapperProvider
import org.springdoc.core.utils.SpringDocUtils
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.Base64

/** The API conventions: list requests and their cursors, and `Idempotency-Key`. */
@AutoConfiguration(after = [EolentSecurityAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Suppress("TooManyFunctions") // One bean for each part of the API.
public class EolentApiAutoConfiguration {
    private val log: System.Logger = System.getLogger(EolentApiAutoConfiguration::class.java.name)

    init {
        // A ListRequest is read from the query string by Eolent; the description lists its parameters, not the object.
        // springdoc keeps this rule in a process-wide singleton, which is the only way it offers. Adding it again (each
        // application context does) changes nothing, and it means the same in every context.
        SpringDocUtils.getConfig().addRequestWrapperToIgnore(ListRequest::class.java, HistoryQuery::class.java)
        // The description is made with springdoc's own mapper, which must name properties as the application's does.
        // Its registry is process-wide too, and keeps one module per name.
        ObjectMapperProvider.registerModules(KotlinIsPropertyNames.module())
    }

    /** A Kotlin property `isOpen` is `isOpen` in every request and response (Spring Boot adds each module bean to its mapper). */
    @Bean
    public fun eolentKotlinIsPropertyNames(): JacksonModule = KotlinIsPropertyNames.module()

    /** The warnings that the rules of a module report (hub `spec/warnings.md`). */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentWarnings(
        modules: ModuleSet,
        access: AccessEvaluator,
    ): Warnings =
        DeclaredWarnings(modules) { permission ->
            val caller = TenantContext.currentCaller
            // As the permission of an operation: a host principal holds it within the tenant it acts in.
            caller != null &&
                access.holds(caller, if (caller.isHost) TenantContext.currentTenantId else caller.tenantId, PermissionName(permission))
        }

    @Bean
    public fun eolentOperationCustomizer(registry: OperationRegistry): EolentOperationCustomizer = EolentOperationCustomizer(registry)

    @Bean
    public fun eolentOpenApiCustomizer(
        kotlin: KotlinRequiredProperties,
        registry: OperationRegistry,
        tenancy: ObjectProvider<TenancyOptions>,
    ): EolentOpenApiCustomizer =
        EolentOpenApiCustomizer(kotlin, if (tenancy.ifAvailable?.isSingle == true) registry.hostOnly else emptySet())

    /** Required properties from Kotlin constructors (springdoc picks up every ModelConverter bean). */
    @Bean
    public fun eolentKotlinRequiredProperties(): KotlinRequiredProperties = KotlinRequiredProperties()

    @Bean
    @ConditionalOnMissingBean
    public fun eolentListCursors(
        properties: EolentProperties,
        clock: Clock,
    ): ListCursors {
        // An empty value counts as unset (an environment file's `EOLENT_CURSOR_KEY=`): a random key and the warning below.
        val configured =
            properties.list.cursorKey
                ?.ifBlank { null }
                ?.let { Base64.getDecoder().decode(it) }
        if (configured == null) {
            log.log(
                System.Logger.Level.WARNING,
                "eolent.list.cursor-key is not set: list cursors use a random key and end with a restart and across instances",
            )
        }
        return ListCursors(configured ?: ListCursors.randomKey(), clock, properties.list.cursorLifetime)
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSoftDeleteEndpoints(access: AccessEvaluator): SoftDeleteEndpoints = SoftDeleteEndpoints(access)

    /** The operations over several records (hub `spec/many-rows.md`). */
    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList") // What a batch needs: the unit of work, the audit trail, the manifests and the texts.
    public fun eolentBulkEndpoints(
        unitOfWork: ObjectProvider<UnitOfWork>,
        audit: ObjectProvider<AuditTrail>,
        modules: ModuleSet,
        localizer: MessageLocalizer,
        cultures: DefaultCultures,
        mapper: ObjectProvider<JsonMapper>,
        @Value("\${eolent.bulk.max-records:${BulkEndpoints.DEFAULT_MAX_RECORDS}}") maxRecords: Int,
    ): BulkEndpoints =
        BulkEndpoints(
            { unitOfWork.getObject() },
            { audit.ifAvailable },
            modules,
            localizer,
            cultures,
            BulkBodies(mapper.getIfAvailable { JsonMapper.builder().build() }, maxRecords),
        )

    /** The history of a record (hub `spec/history.md`), with the audit module's reader, found when a request needs it. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordHistoryEndpoints(
        reader: ObjectProvider<RecordHistoryReader>,
        names: ObjectProvider<PersonNames>,
        access: AccessEvaluator,
        cursors: ListCursors,
        modules: ModuleSet,
    ): RecordHistoryEndpoints = RecordHistoryEndpoints({ reader.ifAvailable }, { names.ifAvailable }, access, cursors, modules)

    /** A manifest with `history` needs the audit module, else the application does not start (hub `spec/history.md`). */
    @Bean
    public fun eolentRecordHistoryCheck(
        reader: ObjectProvider<RecordHistoryReader>,
        modules: ModuleSet,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            val entities = modules.manifests.flatMap { m -> m.entities.filter { it.history }.map { "${m.pascalName}.${it.name}" } }
            check(entities.isEmpty() || reader.ifAvailable != null) {
                "$entities declare history, which is read from the audit log: add the audit module."
            }
        }

    @Bean
    public fun eolentHistoryQueryResolver(): WebMvcConfigurer =
        object : WebMvcConfigurer {
            override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
                resolvers.add(HistoryQueryResolver())
            }
        }

    @Bean
    public fun eolentListRequestResolver(cursors: ListCursors): WebMvcConfigurer =
        object : WebMvcConfigurer {
            override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
                resolvers.add(ListRequestResolver(cursors))
            }
        }

    /** How many lines one record may have (hub `spec/lines.md` section 9): 500, or what the operator sets up to 2000. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentLineLimit(
        @Value("\${eolent.lines.max-per-record:${LineLimit.DEFAULT}}") max: Int,
    ): LineLimit = LineLimit(max)

    /** The import operations (hub `spec/import.md`), with the application's unit of work, found when a request needs it. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentImportEndpoints(
        unitOfWork: ObjectProvider<UnitOfWork>,
        audit: ObjectProvider<AuditTrail>,
        localizer: MessageLocalizer,
        cultures: DefaultCultures,
        mapper: ObjectProvider<JsonMapper>,
        @Value("\${eolent.import.max-rows:${ImportEndpoints.DEFAULT_MAX_ROWS}}") maxRows: Int,
    ): ImportEndpoints =
        ImportEndpoints(
            { unitOfWork.getObject() },
            { audit.ifAvailable },
            localizer,
            cultures,
            mapper.getIfAvailable { JsonMapper.builder().build() },
            maxRows,
        )

    /** An [ImportAction] needs an entity that declares `import` and its permission, else the application does not start. */
    @Bean
    public fun eolentImportCheck(
        actions: ObjectProvider<ImportAction<*>>,
        modules: ModuleSet,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            for (action in actions) {
                val manifest =
                    checkNotNull(modules.find(action.module)) { "The module \"${action.module}\" of the import is not installed." }
                check(manifest.entities.any { it.name == action.entity && it.import }) {
                    "The entity \"${action.entity}\" of the module \"${action.module}\" does not declare import in the manifest."
                }
                check(
                    manifest.permissions.any { it.name == action.importPermission && it.scope == ManifestPermission.Scope.TENANT },
                ) { "The module \"${action.module}\" declares no tenant permission \"${action.importPermission}\"." }
            }
        }

    /** `Idempotency-Key`, with the application's store (the data layer provides one), found when a request needs it. */
    @Bean
    public fun eolentIdempotencyFilter(
        store: ObjectProvider<IdempotencyStore>,
        writer: ProblemWriter,
    ): FilterRegistrationBean<IdempotencyFilter> {
        // Inside the request checks (order + 1), so it runs with the request's caller and tenant.
        return FilterRegistrationBean(IdempotencyFilter({ store.ifAvailable }, writer)).apply { order = Ordered.HIGHEST_PRECEDENCE + 2 }
    }

    /** An operation marked idempotent needs a store: without one its key would protect nothing. */
    @Bean
    public fun eolentIdempotencyCheck(
        registry: OperationRegistry,
        @Qualifier("requestMappingHandlerMapping") mapping: RequestMappingHandlerMapping,
        store: ObjectProvider<IdempotencyStore>,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            val handlers = mapping.handlerMethods.values
            val idempotent = registry.idempotent(handlers)
            check(idempotent.isEmpty() || store.ifAvailable != null) {
                "The operations $idempotent accept Idempotency-Key, but there is no IdempotencyStore (the data layer provides one)."
            }
            // A key belongs to a caller: an operation that runs without one cannot be idempotent.
            val anonymous = handlers.mapNotNull(registry::requirementsOf).filter { it.idempotent && !it.needsCaller }.map { it.operationId }
            check(
                anonymous.isEmpty(),
            ) { "The operations $anonymous accept Idempotency-Key but need no caller, to whom the key would belong." }
            val lists =
                handlers.flatMap { method ->
                    method
                        .getMethodAnnotation(EolentList::class.java)
                        ?.let { spec ->
                            ListQueryParser.problems(spec).map { "$method: $it" }
                        }.orEmpty()
                }
            val undeclared =
                handlers.filter { method ->
                    method.methodParameters.any { it.parameterType == ListRequest::class.java } &&
                        !method.hasMethodAnnotation(EolentList::class.java)
                }
            check(undeclared.isEmpty()) { "These handlers take a ListRequest but are not marked @EolentList: $undeclared" }
            check(lists.isEmpty()) { "The list declarations are not valid:\n" + lists.joinToString("\n") { "  - $it" } }
        }
}
