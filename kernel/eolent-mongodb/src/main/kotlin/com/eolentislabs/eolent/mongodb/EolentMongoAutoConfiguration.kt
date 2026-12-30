package com.eolentislabs.eolent.mongodb

import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.web.platform.ReadinessCheck
import org.bson.BsonDocument
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles

/** The settings of the MongoDB connection (hub `spec/mongodb.md` section 1), the deployment's, under `eolent.mongodb`. */
@ConfigurationProperties("eolent.mongodb")
public data class MongoProperties(
    /** Where MongoDB is and how to sign in. A secret of the deployment: it is never logged. */
    val uri: String = "",
    /** The one database the application uses. */
    val database: String = "",
)

/**
 * The [TenantCollections] of the application and the readiness check of the connection. The server is not contacted at
 * start: the application starts while MongoDB is down. With a `production` or `prod` profile the connection needs TLS.
 */
@AutoConfiguration
@EnableConfigurationProperties(MongoProperties::class)
public class EolentMongoAutoConfiguration {
    @Bean(destroyMethod = "close")
    internal fun eolentMongoConnection(
        properties: MongoProperties,
        environment: Environment,
    ): MongoConnection {
        val connection = MongoConnection(properties.uri, properties.database)
        check(connection.encrypted || !environment.acceptsProfiles(Profiles.of("production", "prod"))) {
            "MongoDB without TLS, or with tlsInsecure, is not for production: add tls=true to eolent.mongodb.uri."
        }
        return connection
    }

    @Bean
    internal fun eolentTenantCollections(
        connection: MongoConnection,
        ids: ObjectProvider<IdGenerator>,
    ): TenantCollections {
        val generator = ids.getIfAvailable { UuidV7Generator() }
        return object : TenantCollections {
            override fun collection(name: String): TenantCollection {
                require(name.isNotBlank()) { "A collection has a name." }
                return MongoTenantCollection({ connection.database().getCollection(name, BsonDocument::class.java) }, generator)
            }
        }
    }

    @Bean
    internal fun eolentMongoReadiness(connection: MongoConnection): ReadinessCheck = MongoReadiness(connection)
}
