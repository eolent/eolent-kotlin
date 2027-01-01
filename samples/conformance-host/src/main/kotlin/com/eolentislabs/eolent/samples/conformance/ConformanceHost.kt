package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.web.DiscoveredModules
import com.eolentislabs.eolent.web.ModuleDiscovery
import com.eolentislabs.eolent.web.platform.OwnTokenIssuer
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/** The tenants and principals of conformance/fixtures: the same ids as the hub's example fixtures. */
object Seed {
    val ALPHA = TenantInfo(UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"), "alpha", TenantStatus.ACTIVE, "Alpha")
    val BETA = TenantInfo(UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"), "beta", TenantStatus.ACTIVE, "Beta")

    /** The tenant of the group tests whose only administrator comes from the administrators' group. */
    val GAMMA = TenantInfo(UUID.fromString("d3e5f7a9-2b4c-4d6e-8f0a-1b2c3d4e5f60"), "gamma", TenantStatus.ACTIVE, "Gamma")
    val TENANT_A = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000a"), ALPHA.id)
    val TENANT_B = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-00000000000b"), BETA.id)
    val TENANT_A_LIMITED = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000a1"), ALPHA.id)

    /** A disabled user of tenant A (people lookup category), whose token still verifies. */
    val DISABLED_MEMBER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000e1"), ALPHA.id)
    val RA_ADMIN = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c1"), ALPHA.id)
    val RA_MEMBER1 = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c2"), ALPHA.id)
    val RA_MEMBER2 = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c3"), ALPHA.id)
    val RA_OUTSIDER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c4"), ALPHA.id)
    val RA_READER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c5"), ALPHA.id)
    val RA_AUDITOR = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000c6"), ALPHA.id)

    /** The principals of the own records category, by the environment variable of their token. */
    val RECORD_ACCESS =
        linkedMapOf(
            "EOLENT_TOKEN_RA_ADMIN" to RA_ADMIN,
            "EOLENT_TOKEN_RA_MEMBER1" to RA_MEMBER1,
            "EOLENT_TOKEN_RA_MEMBER2" to RA_MEMBER2,
            "EOLENT_TOKEN_RA_OUTSIDER" to RA_OUTSIDER,
            "EOLENT_TOKEN_RA_READER" to RA_READER,
            "EOLENT_TOKEN_RA_AUDITOR" to RA_AUDITOR,
        )

    val SR_ADMIN = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000d1"), ALPHA.id)
    val SR_DELEGATE = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000d2"), ALPHA.id)

    /** The principals of the sign-in reset category, by the environment variable of their token. */
    val SIGN_IN_RESET =
        linkedMapOf(
            "EOLENT_TOKEN_SR_ADMIN" to SR_ADMIN,
            "EOLENT_TOKEN_SR_DELEGATE" to SR_DELEGATE,
        )

    val SD_RESTORER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000b1"), ALPHA.id)
    val SD_PURGER = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000b2"), ALPHA.id)
    val SD_PLAIN = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-0000000000b3"), ALPHA.id)

    /** An agent of tenant A that acts for [TENANT_A]'s user and holds the ordinary note permissions (fixtures `softDelete.agent`). */
    val SD_AGENT = Caller(PrincipalKind.AGENT, UUID.fromString("0192f000-0000-7000-8000-0000000000b4"), ALPHA.id, TENANT_A.id)

    /** The principals of the soft delete category (multi profile only), by the environment variable of their token. */
    val SOFT_DELETE =
        linkedMapOf(
            "EOLENT_TOKEN_SD_RESTORER" to SD_RESTORER,
            "EOLENT_TOKEN_SD_PURGER" to SD_PURGER,
            "EOLENT_TOKEN_SD_PLAIN" to SD_PLAIN,
            "EOLENT_TOKEN_SD_AGENT" to SD_AGENT,
        )

    /** The principals of the import category (multi profile only), by the environment variable of their token. */
    val IMPORT =
        linkedMapOf(
            "EOLENT_TOKEN_IM_CREATOR" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000101"), ALPHA.id),
            "EOLENT_TOKEN_IM_IMPORTER" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000102"), ALPHA.id),
        )

    /** The principals of the lines category (multi profile only), by the environment variable of their token. */
    val LINES =
        linkedMapOf(
            "EOLENT_TOKEN_LN_READER" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000201"), ALPHA.id),
            "EOLENT_TOKEN_LN_NONE" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000202"), ALPHA.id),
            "EOLENT_TOKEN_LN_OWNER" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000203"), ALPHA.id),
            "EOLENT_TOKEN_LN_OTHER" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000204"), ALPHA.id),
            "EOLENT_TOKEN_LN_AUDITOR" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000205"), ALPHA.id),
        )

    /** The principals of the history category (multi profile only), by the environment variable of their token. */
    val HISTORY =
        linkedMapOf(
            "EOLENT_TOKEN_HS_READER" to history("301"),
            "EOLENT_TOKEN_HS_NOHISTORY" to history("302"),
            "EOLENT_TOKEN_HS_NOREAD" to history("303"),
            // An agent that acts for tenant A's user: it holds no Everyone role, so it sees no names.
            "EOLENT_TOKEN_HS_NONAMES" to history("304").copy(kind = PrincipalKind.AGENT, onBehalfOf = TENANT_A.id),
            "EOLENT_TOKEN_HS_NOREFERENCE" to history("305"),
            "EOLENT_TOKEN_HS_OWNER" to history("306"),
            "EOLENT_TOKEN_HS_OTHER" to history("307"),
        )

    /** The principals of the category many rows (multi profile only), by the environment variable of their token. */
    val BULK =
        linkedMapOf(
            "EOLENT_TOKEN_BK_NOMANY" to bulk("401"),
            "EOLENT_TOKEN_BK_NOSINGLE" to bulk("402"),
            "EOLENT_TOKEN_BK_NORESTORE" to bulk("403"),
            "EOLENT_TOKEN_BK_OWNER" to bulk("404"),
            "EOLENT_TOKEN_BK_OTHER" to bulk("405"),
            "EOLENT_TOKEN_BK_AUDITOR" to bulk("406"),
        )

    /** The one of the category warnings (multi profile only): may change deals, not confirm the name of another deal. */
    val WARNINGS =
        linkedMapOf(
            "EOLENT_TOKEN_WR_NOCONFIRM" to Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000501"), ALPHA.id),
        )

    private fun bulk(suffix: String) = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000$suffix"), ALPHA.id)

    private fun history(suffix: String) = Caller(PrincipalKind.USER, UUID.fromString("0192f000-0000-7000-8000-000000000$suffix"), ALPHA.id)

    val HOST = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f0"))
    val HOST_SWITCH = Caller(PrincipalKind.HOST, UUID.fromString("0192f000-0000-7000-8000-0000000000f1"))

    /**
     * The principals of the profile `single`, whose built-in tenant is [ALPHA]: no host principals and no second tenant. The
     * people of a single deployment have tokens without `tenant_id` (hub ADR 0017), the one exception being
     * `EOLENT_TOKEN_OTHER_TENANT_CLAIM`, a token of tenant A's user that names [BETA].
     */
    val SINGLE_PRINCIPALS =
        linkedMapOf(
            "EOLENT_TOKEN_TENANT_A" to TENANT_A,
            "EOLENT_TOKEN_TENANT_A_LIMITED" to TENANT_A_LIMITED,
            "EOLENT_TOKEN_DISABLED_MEMBER" to DISABLED_MEMBER,
            "EOLENT_TOKEN_NO_TENANT_CLAIM" to TENANT_A,
        ) + RECORD_ACCESS + SIGN_IN_RESET

    /** The environment variables of the fixtures file and the principal each names. */
    val PRINCIPALS =
        linkedMapOf(
            "EOLENT_TOKEN_TENANT_A" to TENANT_A,
            "EOLENT_TOKEN_TENANT_B" to TENANT_B,
            "EOLENT_TOKEN_TENANT_A_LIMITED" to TENANT_A_LIMITED,
            "EOLENT_TOKEN_DISABLED_MEMBER" to DISABLED_MEMBER,
            "EOLENT_TOKEN_HOST" to HOST,
            "EOLENT_TOKEN_HOST_SWITCH" to HOST_SWITCH,
        ) + RECORD_ACCESS + SIGN_IN_RESET + SOFT_DELETE + IMPORT + LINES + HISTORY + BULK + WARNINGS
}

/**
 * The tokens of people the sample's identity provider signs in, as a company's identity provider would: issuer
 * [ISSUER], the person's own subject, a verified address `<subject>@<tenant slug>.example` and a groups claim. Signed
 * with the sample's public key, so for tests only. The identity module binds such a person to a user of the tenant (an
 * invitation of the address, else auto-provisioning) or to the host operator registered with the issuer and subject. A
 * subject that is a principal id (a seeded user) gets a token of the sample's own issuer instead, which names the user
 * itself: a seeded user is active already, so no sign-in binds a provider's person to it.
 */
class ProviderTokens(
    secret: String,
) {
    private val signer = MACSigner(secret.toByteArray())
    private val slugs = listOf(Seed.ALPHA, Seed.BETA, Seed.GAMMA).associate { it.id to it.slug }

    /** A token of [subject] in [tenant] (none: a host operator's), with [groups] (null: no groups claim). */
    fun issue(
        subject: String,
        tenant: UUID?,
        groups: List<String>?,
        lifetime: Duration,
    ): String {
        val now = Instant.now()
        val own = runCatching { UUID.fromString(subject) }.isSuccess
        val claims =
            JWTClaimsSet
                .Builder()
                .issuer(if (own) OwnTokenIssuer.ISSUER else ISSUER)
                .subject(subject)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now + lifetime))
                .jwtID(UUID.randomUUID().toString())
                .apply {
                    tenant?.let {
                        claim("tenant_id", it.toString())
                        if (own) return@let
                        claim("email", "$subject@${requireNotNull(slugs[it]) { "Unknown tenant $it." }}.example")
                        claim("email_verified", true)
                    }
                    groups?.let { claim("groups", it) }
                }.build()
        return SignedJWT(JWSHeader(JWSAlgorithm.HS256), claims).apply { sign(signer) }.serialize()
    }

    companion object {
        const val ISSUER: String = "urn:eolent:conformance-provider"

        /** The person whose grants come from the permission service in the external grants run. */
        const val EXTERNAL_MEMBER: String = "conformance-external-member"
    }
}

/**
 * The group token endpoint of the hub's conformance suite (EOLENT_GROUP_TOKEN_URL, hub conformance/lib/groups.mjs):
 * `POST /group-tokens` with `{"subject", "tenantId", "groups"}` answers `{"token"}`, a [ProviderTokens] token that lives
 * 60 seconds. A listener of its own on the loopback interface, at EOLENT_GROUP_TOKENS_PORT, so it is never part of the
 * API or its description.
 */
class GroupTokenEndpoint(
    tokens: ProviderTokens,
    port: Int,
) : DisposableBean {
    private val mapper = JsonMapper.builder().build()
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0).apply {
            createContext("/group-tokens") { exchange ->
                val (status, body) =
                    runCatching {
                        check(exchange.requestMethod == "POST") { "POST only." }
                        val request = mapper.readTree(exchange.requestBody.readAllBytes())
                        val subject = request.path("subject").asString()
                        require(subject.isNotBlank()) { "A subject is required." }
                        val tenant =
                            request
                                .path(
                                    "tenantId",
                                ).takeIf { !it.isNull && !it.isMissingNode }
                                ?.let { UUID.fromString(it.asString()) }
                        val groups = request.get("groups")?.let { node -> node.values().map { it.asString() } }
                        200 to
                            mapper.writeValueAsString(
                                mapOf("token" to tokens.issue(subject, tenant, groups, Duration.ofSeconds(TOKEN_SECONDS))),
                            )
                    }.getOrElse { 400 to mapper.writeValueAsString(mapOf("error" to it.message)) }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    override fun destroy() {
        server.stop(0)
    }

    private companion object {
        const val TOKEN_SECONDS = 60L
    }
}

/**
 * The conformance sample. Every principal holds what the identity module gives it: the tenants' users through
 * eolent.identity.seed, the host principals through eolent.identity.host-seed (application.properties).
 */
@SpringBootApplication(proxyBeanMethods = false)
open class ConformanceHost {
    /**
     * The sample's test identity provider, only where the host has its own key: a host that signs people in with a real
     * identity provider (reference-idp.properties) has none.
     */
    @Bean
    fun providerTokens(
        @Value("\${eolent.jwt.secret:}") secret: String,
    ): ProviderTokens? = secret.takeIf { it.isNotBlank() }?.let(::ProviderTokens)

    /**
     * The modules on the classpath, less the tenants module under the profile `single`: the sample's jar carries it for the
     * multi deployment, and a single deployment refuses it (WithoutTenantsModule leaves its
     * auto-configuration out).
     */
    @Bean
    fun modules(
        @Value("\${eolent.tenancy.mode:multi}") mode: String,
    ): DiscoveredModules {
        val found = ModuleDiscovery.discover()
        if (mode != "single") return found
        return DiscoveredModules(found.manifests.filter { it.name != "tenants" }, found.messages)
    }

    /** The group token endpoint, only when EOLENT_GROUP_TOKENS_PORT names a port. */
    @Bean
    fun groupTokenEndpoint(
        tokens: ObjectProvider<ProviderTokens>,
        @Value("\${EOLENT_GROUP_TOKENS_PORT:}") port: String,
    ): GroupTokenEndpoint? =
        port.takeIf { it.isNotBlank() }?.let {
            GroupTokenEndpoint(
                checkNotNull(tokens.ifAvailable) {
                    "EOLENT_GROUP_TOKENS_PORT is set, but the host has no key (eolent.jwt.secret)."
                },
                it.toInt(),
            )
        }

    /**
     * Writes each principal's token to the file the CI job reads (EOLENT_SAMPLE_TOKENS_FILE), as KEY=value lines. A host
     * that signs people in with an identity provider has no key of its own: asked for the file, it does not start.
     */
    @Bean
    fun tokensFile(
        tokens: ObjectProvider<OwnTokenIssuer>,
        provider: ObjectProvider<ProviderTokens>,
        @Value("\${eolent.tenancy.mode:multi}") mode: String,
        @Value("\${EOLENT_SAMPLE_TOKENS_FILE:}") file: String,
    ): ApplicationRunner =
        ApplicationRunner {
            if (file.isNotBlank()) {
                // Asked for tokens without a key to sign them: an error, not an empty file the suite would fail on later.
                val issuer =
                    checkNotNull(tokens.ifAvailable) { "EOLENT_SAMPLE_TOKENS_FILE is set, but the host has no key (eolent.jwt.secret)." }
                if (mode == "single") {
                    // No tenant_id in a person's token; the suite's token naming another tenant is the one exception.
                    val others = Seed.TENANT_A.copy(tenantId = Seed.BETA.id)
                    Files.writeString(
                        Path.of(file),
                        Seed.SINGLE_PRINCIPALS.entries.joinToString("\n", postfix = "\n") { (name, caller) ->
                            "$name=${issuer.issue(caller, tenantClaim = false)}"
                        } + "EOLENT_TOKEN_OTHER_TENANT_CLAIM=${issuer.issue(others)}\n",
                    )
                    return@ApplicationRunner
                }
                // The external grants run's person, whose grants come from the permission service: an hour, no groups.
                val external =
                    checkNotNull(
                        provider.ifAvailable,
                    ).issue(ProviderTokens.EXTERNAL_MEMBER, Seed.ALPHA.id, null, Duration.ofHours(1))
                Files.writeString(
                    Path.of(file),
                    Seed.PRINCIPALS.entries.joinToString("\n", postfix = "\n") { (name, caller) -> "$name=${issuer.issue(caller)}" } +
                        "EOLENT_TOKEN_EXTERNAL=$external\n",
                )
            }
        }
}

fun main(args: Array<String>) {
    runApplication<ConformanceHost>(*args)
}
