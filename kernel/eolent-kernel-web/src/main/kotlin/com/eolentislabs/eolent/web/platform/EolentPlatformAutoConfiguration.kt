package com.eolentislabs.eolent.web.platform

import com.eolentislabs.eolent.kernel.persistence.DataReadiness
import com.eolentislabs.eolent.web.EolentProperties
import com.eolentislabs.eolent.web.security.EolentSecurityAutoConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.type.AnnotatedTypeMetadata
import java.time.Clock

/** The platform endpoints of a host: health and the issuer of its own tokens. The localization resources are the localization module's. */
@AutoConfiguration(after = [EolentSecurityAutoConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class EolentPlatformAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public fun eolentHealthController(
        checks: ObjectProvider<ReadinessCheck>,
        data: ObjectProvider<DataReadiness>,
        clock: Clock,
    ): HealthController =
        HealthController(
            checks.orderedStream().toList() +
                data.orderedStream().map { ReadinessCheck { if (it.isReady()) null else ReadinessReasons.NOT_READY } }.toList(),
            clock,
        )

    /** `/health/ready` checks every database of the application (every `DataSource` bean). */
    @Bean
    public fun eolentDatabaseReadiness(dataSource: ObjectProvider<javax.sql.DataSource>): ReadinessCheck =
        DatabaseReadiness { dataSource.orderedStream().toList() }

    /** `/health/ready` is not ready until the start-up runners (seeds, bootstrap) have returned and the host takes traffic. */
    @Bean
    public fun eolentStartupReadiness(availability: ObjectProvider<ApplicationAvailability>): ReadinessCheck =
        StartupReadiness { availability.ifAvailable }

    @Bean
    @ConditionalOnMissingBean
    @Conditional(JwtSecretSet::class)
    public fun eolentOwnTokenIssuer(
        properties: EolentProperties,
        clock: Clock,
    ): OwnTokenIssuer =
        OwnTokenIssuer(
            checkNotNull(properties.jwt.secret),
            clock,
            audience = properties.jwt.audience?.ifBlank { null },
        )
}

/** `eolent.jwt.secret` is set and not empty: an empty value counts as unset, as for every `eolent.jwt.*` setting. */
internal class JwtSecretSet : Condition {
    override fun matches(
        context: ConditionContext,
        metadata: AnnotatedTypeMetadata,
    ): Boolean = !context.environment.getProperty("eolent.jwt.secret").isNullOrBlank()
}
