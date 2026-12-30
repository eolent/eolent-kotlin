package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.audit.AuditOptions
import com.eolentislabs.eolent.kernel.audit.DeniedAuditLimiter
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.loading.LoadProgramMarker
import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.kernel.localization.SettingsDefaultCultures
import com.eolentislabs.eolent.kernel.manifest.ManifestOptions
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.settings.Settings
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.core.env.Environment
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver
import java.time.Clock

/**
 * The kernel of an Eolent application: the modules on the classpath, checked as one set, the messages of every module
 * and of the platform, the default cultures, the clock, the ids and the shared audit limiter. Each bean backs off when
 * the application declares its own.
 */
@AutoConfiguration
public class EolentKernelAutoConfiguration {
    /**
     * Stops the start while the environment still sets the removed fixed tenant. It is made for every application that
     * uses the kernel, web or not, and a host's own `TenancyOptions` does not bypass it.
     */
    @Bean
    public fun eolentRemovedSettingsCheck(environment: Environment): RemovedSettingsCheck {
        refuseRemovedFixedTenant(environment)
        return RemovedSettingsCheck()
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentDiscoveredModules(): DiscoveredModules = ModuleDiscovery.discover()

    @Bean
    @ConditionalOnMissingBean
    public fun eolentManifestOptions(): ManifestOptions = ManifestOptions()

    @Bean
    @ConditionalOnMissingBean
    public fun eolentModuleSet(
        modules: DiscoveredModules,
        options: ManifestOptions,
    ): ModuleSet = ModuleSet.of(modules.manifests, options)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentMessageLocalizer(modules: DiscoveredModules): MessageLocalizer =
        MessageLocalizer(listOf(MessageLocalizer.platform()) + modules.messages)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentDefaultCultures(settings: ObjectProvider<Settings>): DefaultCultures =
        settings.ifAvailable?.let(::SettingsDefaultCultures) ?: DefaultCultures.ENGLISH

    @Bean
    @ConditionalOnMissingBean
    public fun eolentClock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    public fun eolentIdGenerator(clock: Clock): IdGenerator = UuidV7Generator(clock)

    /** One limiter for the whole application: denied entries and refused tenant switches share each actor's window. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentDeniedAuditLimiter(options: ObjectProvider<AuditOptions>): DeniedAuditLimiter =
        DeniedAuditLimiter(options.getIfAvailable { AuditOptions() })
}

/** The check that a web application which serves requests is not a load program was made. */
public class NoLoadInWeb

/**
 * Eolent on Spring MVC: problem details for every error, from Spring MVC, from filters and from the servlet container,
 * and the trace of each request.
 */
@AutoConfiguration(
    after = [EolentKernelAutoConfiguration::class],
    before = [WebMvcAutoConfiguration::class, ErrorMvcAutoConfiguration::class],
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class EolentWebAutoConfiguration {
    private companion object {
        const val NO_PORT = "-1"
    }

    /**
     * No HTTP route may reach a load of old data (hub `spec/load.md` section 2). A load program is the application started
     * without a port to listen on, which is what `LoadProgram` of `eolent-kernel-load` does; every other application that
     * has the load registered does not start.
     */
    @Bean
    public fun eolentNoLoadInWebCheck(
        load: ObjectProvider<LoadProgramMarker>,
        environment: Environment,
    ): NoLoadInWeb {
        val silent =
            environment.getProperty("server.port") == NO_PORT &&
                environment.getProperty("management.server.port", NO_PORT) == NO_PORT
        check(load.ifAvailable == null || silent) {
            "A web application does not load old data (spec/load.md section 2): remove EolentLoadConfiguration from it, " +
                "and run the load as a program of its own, started with LoadProgram."
        }
        return NoLoadInWeb()
    }

    @Bean
    @ConditionalOnMissingBean
    public fun eolentProblemWriter(
        localizer: MessageLocalizer,
        defaults: DefaultCultures,
    ): ProblemWriter = ProblemWriter(localizer, defaults)

    // Not a bean of its own: the DispatcherServlet would then use it directly, ahead of the application's @ExceptionHandler
    // methods. It takes part only through the list of Spring MVC's resolvers, at the place chosen below.
    @Bean
    public fun eolentProblemResolverRegistration(
        writer: ProblemWriter,
        audit: ObjectProvider<com.eolentislabs.eolent.web.security.SecurityAudit>,
        unique: ObjectProvider<com.eolentislabs.eolent.kernel.persistence.UniqueRules>,
    ): WebMvcConfigurer =
        object : WebMvcConfigurer {
            private val resolver = ProblemExceptionResolver(writer, { audit.ifAvailable?.denied }, { unique.ifAvailable })

            // Right after the resolver of @ExceptionHandler methods, so an application's own handlers still run first, and
            // before Spring's other resolvers, whose responses are not problem details.
            override fun extendHandlerExceptionResolvers(resolvers: MutableList<HandlerExceptionResolver>) {
                val handlers = resolvers.indexOfFirst { it is ExceptionHandlerExceptionResolver }
                resolvers.add(handlers + 1, resolver)
            }
        }

    @Bean
    public fun eolentRequestTraceFilter(): FilterRegistrationBean<RequestTraceFilter> =
        FilterRegistrationBean(RequestTraceFilter()).apply { order = Ordered.HIGHEST_PRECEDENCE }

    /** Errors the servlet container answers itself (a filter that failed, a request it refused) become problem details. */
    @Bean
    @ConditionalOnMissingBean(ErrorController::class)
    public fun eolentErrorController(writer: ProblemWriter): ProblemErrorController = ProblemErrorController(writer)
}

/** The servlet container's error page, as problem details. */
@org.springframework.stereotype.Controller
public class ProblemErrorController(
    private val writer: ProblemWriter,
) : ErrorController {
    @RequestMapping("\${server.error.path:\${error.path:/error}}")
    public fun error(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int ?: INTERNAL
        // Only an error status has a platform code; anything else the container reports here is a failure of its own.
        writer.write(request, response, Problem.forStatus(if (status in CLIENT_ERROR..LAST_ERROR) status else INTERNAL))
    }

    private companion object {
        const val CLIENT_ERROR = 400
        const val INTERNAL = 500
        const val LAST_ERROR = 599
    }
}

/** Marks that the removed settings were looked for at start-up. */
public class RemovedSettingsCheck

/** The key of the removed fixed tenant. Spring Boot ignores unknown keys when binding, so it is looked up by name. */
internal const val REMOVED_FIXED_TENANT_KEY: String = "eolent.tenancy.fixed-tenant-id"

/**
 * Stops the start when the environment still sets the removed fixed tenant (in any form Spring Boot reads the key:
 * properties, YAML, `EOLENT_TENANCY_FIXED_TENANT_ID`, command line). Dropped one release after its removal.
 */
internal fun refuseRemovedFixedTenant(environment: Environment) {
    check(!Binder.get(environment).bind(REMOVED_FIXED_TENANT_KEY, String::class.java).isBound) {
        "$REMOVED_FIXED_TENANT_KEY was removed. A deployment with one tenant sets eolent.tenancy.mode=single " +
            "and eolent.tenancy.built-in-tenant-id; a deployment with several tenants sets mode=multi and no fixed tenant."
    }
}
