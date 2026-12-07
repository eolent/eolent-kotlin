package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.InitializingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.time.Duration

/**
 * Grants from an external source (hub ADR 0016, `spec/permissions.md` section 2): the startup check of the mapping, and
 * `409 Eolent.ExternallyManaged` for the identity module's operations that change roles, their grants or role
 * assignments, which would edit data that decides nothing. The host operation that invites a tenant administrator stays.
 */
@Configuration(proxyBeanMethods = false)
public class ExternalGrantsConfiguration {
    @Bean
    public fun eolentExternalGrantsCheck(
        properties: IdentityProperties,
        modules: ModuleSet,
    ): InitializingBean =
        InitializingBean {
            val problems = problems(properties.externalGrants, modules)
            check(problems.isEmpty()) { problems.joinToString(" ") }
        }

    @Bean
    public fun eolentExternallyManagedOperations(properties: IdentityProperties): WebMvcConfigurer =
        object : WebMvcConfigurer {
            override fun addInterceptors(registry: InterceptorRegistry) {
                if (properties.externalGrants.enabled) registry.addInterceptor(ExternallyManagedInterceptor)
            }
        }

    internal object ExternallyManagedInterceptor : HandlerInterceptor {
        override fun preHandle(
            request: HttpServletRequest,
            response: HttpServletResponse,
            handler: Any,
        ): Boolean {
            val operation = (handler as? HandlerMethod)?.getMethodAnnotation(EolentOperation::class.java)?.id
            if (operation in MANAGED) {
                throw PlatformException(PlatformErrors.EXTERNALLY_MANAGED, "Roles and grants are managed by the external source.")
            }
            return true
        }
    }

    internal companion object {
        /** The operations that change roles, the permissions of roles or role assignments. */
        val MANAGED: Set<String> =
            setOf(
                "identityRolesCreate",
                "identityRolesUpdate",
                "identityRolesDelete",
                "identityRolesGrantsAdd",
                "identityRolesGrantsRemove",
                "identityUsersRolesAssign",
                "identityUsersRolesUnassign",
                "identityHostRolesCreate",
                "identityHostRolesDelete",
                "identityHostRolesGrantsAdd",
                "identityHostRolesGrantsRemove",
                "identityHostOperatorsRolesAssign",
                "identityHostOperatorsRolesUnassign",
            )

        private val MAX_CACHE: Duration = Duration.ofSeconds(60)

        fun problems(
            external: IdentityProperties.ExternalGrants,
            modules: ModuleSet,
        ): List<String> {
            val prefix = "eolent.identity.external-grants"
            // A mapping without a check URI (a typo in its key, say) would be ignored silently.
            if (!external.enabled) {
                return listOfNotNull(
                    "$prefix.mapping is set but $prefix.check-uri is empty: the mapping has no effect.".takeIf {
                        external.mapping.isNotEmpty()
                    },
                )
            }
            val template = external.checkUri.orEmpty()
            val rows =
                external.mapping.flatMapIndexed { index, row ->
                    val host = row.scope.equals("host", ignoreCase = true)
                    listOfNotNull(
                        "$prefix.mapping[$index] needs a resource and a verb.".takeIf {
                            row.resource.isNullOrBlank() ||
                                row.verb.isNullOrBlank()
                        },
                        "$prefix.mapping[$index].scope is tenant or host.".takeIf {
                            !host &&
                                !row.scope.equals(
                                    "tenant",
                                    ignoreCase = true,
                                )
                        },
                    ) + row.grants.mapNotNull { name -> grantProblem("$prefix.mapping[$index]", name, host, modules) }
                }
            return listOfNotNull(
                "$prefix.check-uri is an absolute http(s) URI.".takeIf { !external.checkUri!!.matches(Regex("https?://.+")) },
                "$prefix.allowed-pointer is a JSON Pointer.".takeIf { !external.allowedPointer.startsWith("/") },
                "$prefix.cache-duration is between 0 and 60 seconds.".takeIf {
                    external.cacheDuration.isNegative ||
                        external.cacheDuration > MAX_CACHE
                },
                "$prefix.timeout is positive.".takeIf { external.timeout.isNegative || external.timeout.isZero },
                "$prefix.mapping is empty: nobody would hold anything.".takeIf { external.mapping.isEmpty() },
                "$prefix.check-uri has no {subject}: every person would get the same answer.".takeIf {
                    "{subject}" !in template
                },
                "$prefix.check-uri has no {resource} for the mapping's several resources: they would get the same answer.".takeIf {
                    external.mapping
                        .map { it.resource }
                        .distinct()
                        .size > 1 && "{resource}" !in template
                },
                "$prefix.check-uri has no {verb} for the mapping's several verbs: they would get the same answer.".takeIf {
                    external.mapping
                        .map { it.verb }
                        .distinct()
                        .size > 1 && "{verb}" !in template
                },
            ) + rows
        }

        // A grant names a permission an installed module declares, with the scope of its row.
        private fun grantProblem(
            where: String,
            name: String,
            host: Boolean,
            modules: ModuleSet,
        ): String? {
            val permission = runCatching { PermissionName(name) }.getOrNull()?.takeIf { it in modules.permissions }
            val scope = permission?.let { modules.permissions.definitionOf(it).scope }
            return when {
                permission == null -> "$where grants \"$name\", which no installed module declares."
                host && scope != PermissionScope.HOST -> "$where is a host row but \"$name\" is not a host permission."
                !host && scope != PermissionScope.TENANT -> "$where is a tenant row but \"$name\" is not a tenant permission."
                else -> null
            }
        }
    }
}
