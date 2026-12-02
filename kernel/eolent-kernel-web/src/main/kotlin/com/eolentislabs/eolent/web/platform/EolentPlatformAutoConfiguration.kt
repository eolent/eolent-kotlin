package com.eolentislabs.eolent.web.platform

import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import com.eolentislabs.eolent.web.EolentProperties
import com.eolentislabs.eolent.web.security.EolentSecurityAutoConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.type.AnnotatedTypeMetadata
import java.time.Clock

/** The platform endpoints of a host: health, the localization resources, and the issuer of its own tokens. */
@AutoConfiguration(after = [EolentSecurityAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class EolentPlatformAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentHealthController(
        checks: ObjectProvider<ReadinessCheck>,
        clock: Clock,
    ): HealthController = HealthController(checks.orderedStream().toList(), clock)

    /** The operation of the platform module `localization`, registered only when that module is installed. */
    @Bean
    @ConditionalOnMissingBean
    @Conditional(LocalizationInstalled::class)
    public fun eolentLocalizationResourcesController(
        localizer: MessageLocalizer,
        defaults: DefaultCultures,
    ): LocalizationResourcesController = LocalizationResourcesController(localizer, defaults)

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty("eolent.jwt.secret")
    public fun eolentOwnTokenIssuer(
        properties: EolentProperties,
        clock: Clock,
    ): OwnTokenIssuer = OwnTokenIssuer(checkNotNull(properties.jwt.secret), clock)

    /** True when an installed module declares `localizationResourcesGet`; read from the modules on the classpath. */
    public class LocalizationInstalled : org.springframework.context.annotation.Condition {
        override fun matches(
            context: ConditionContext,
            metadata: AnnotatedTypeMetadata,
        ): Boolean {
            // The manifests themselves, not the ModuleSet bean: a condition must not create beans.
            val resolver =
                org.springframework.core.io.support
                    .PathMatchingResourcePatternResolver(context.classLoader)
            return resolver.getResources(com.eolentislabs.eolent.web.ModuleDiscovery.PATTERN).any { resource ->
                resource.inputStream
                    .use {
                        com.eolentislabs.eolent.kernel.manifest.ManifestReader
                            .read(it, resource.description)
                    }.operations
                    .any { it.operationId == OPERATION }
            }
        }
    }

    private companion object {
        const val OPERATION = "localizationResourcesGet"
    }
}
