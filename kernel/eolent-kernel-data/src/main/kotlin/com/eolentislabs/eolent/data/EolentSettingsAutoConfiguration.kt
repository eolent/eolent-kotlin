package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.links.RecordLinkSigner
import com.eolentislabs.eolent.kernel.links.SecretRecordLinkSigner
import com.eolentislabs.eolent.kernel.links.UnavailableRecordLinkSigner
import com.eolentislabs.eolent.kernel.manifest.ManifestSetting
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import com.eolentislabs.eolent.kernel.secrets.SecretProtector
import com.eolentislabs.eolent.kernel.settings.SettingStore
import com.eolentislabs.eolent.kernel.settings.Settings
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.nio.file.Path
import java.time.Clock
import javax.sql.DataSource

/**
 * The settings of the modules (hub module schema `settings`) stored in the application's database ([JdbcSettingStore]),
 * unless the application declares its own [SettingStore], and the [Settings] that read and write them. With them, the
 * setting `Localization.DefaultCulture` of the localization module decides the default cultures. It runs after the web
 * kernel, which reads the installed modules: an application without them has no settings to read.
 */
@AutoConfiguration(
    after = [EolentUnitOfWorkAutoConfiguration::class],
    afterName = ["com.eolentislabs.eolent.web.EolentKernelAutoConfiguration"],
)
@ConditionalOnBean(EolentSchema::class)
@EnableConfigurationProperties(SecretsProperties::class)
public class EolentSettingsAutoConfiguration {
    /**
     * The key ring of secret values, from `eolent.secrets.keys-path` (a folder of `<id>.key` files) or
     * `eolent.secrets.inline-keys` (for development and tests), with `eolent.secrets.current-key`. None when neither is
     * configured: then a secret can be neither written nor read, and a production host with a secret setting does not start.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSecretProtector(
        properties: SecretsProperties,
        modules: ObjectProvider<ModuleSet>,
        environment: Environment,
        columns: ObjectProvider<SecretColumn>,
    ): SecretProtectorHolder {
        val production = environment.acceptsProfiles(Profiles.of("production", "prod"))
        // Inline keys sit in the configuration next to everything else: for development and tests, never production.
        check(!production || properties.inlineKeys.isEmpty()) {
            "eolent.secrets.inline-keys is for development and tests: a production host keeps its keys in eolent.secrets.keys-path."
        }
        val ring =
            when {
                // A key folder without a current key is a deployment that has made no key yet: no ring, as with no folder.
                properties.currentKey.isNullOrBlank() && properties.inlineKeys.isEmpty() -> null

                properties.keysPath != null -> SecretKeyRing.fromFolder(properties.keysPath, requireCurrent(properties))

                properties.inlineKeys.isNotEmpty() -> SecretKeyRing.fromBase64(properties.inlineKeys, requireCurrent(properties))

                else -> null
            }
        val secrets =
            modules.ifAvailable
                ?.manifests
                ?.flatMap { it.settings }
                ?.filter { it.valueType == ManifestSetting.ValueType.SECRET }
                .orEmpty()
        check(ring != null || secrets.isEmpty() || !production) {
            "The installed modules declare secret settings (${secrets.joinToString { it.name }}), but no key ring is configured: set " +
                "eolent.secrets.keys-path and eolent.secrets.current-key. Without the keys every stored secret is unreadable."
        }
        val records =
            columns
                .orderedStream()
                .map { it.module }
                .toList()
                .distinct()
        check(ring != null || records.isEmpty() || !production) {
            "The modules ${records.joinToString()} store secrets of records, but no key ring is configured: set " +
                "eolent.secrets.keys-path and eolent.secrets.current-key."
        }
        return SecretProtectorHolder(ring?.let(::AesGcmSecretProtector))
    }

    /** Signs and checks links to records with the key ring (purpose `Eolent.RecordLinks.v1/<purpose>`); with no ring it signs nothing. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordLinkSigner(
        secrets: SecretProtectorHolder,
        clock: ObjectProvider<Clock>,
    ): RecordLinkSigner =
        secrets.protector?.let { SecretRecordLinkSigner(it, clock.getIfAvailable { Clock.systemUTC() }) }
            ?: UnavailableRecordLinkSigner()

    /** The secrets of records (hub `spec/settings.md` section 2a); without a key ring it can protect and reveal nothing. */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentRecordSecrets(secrets: SecretProtectorHolder): RecordSecrets = RecordSecrets(secrets.protector)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSecretColumnRows(
        dataSource: DataSource,
        schema: EolentSchema,
        secrets: RecordSecrets,
    ): SecretColumnRows = SecretColumnRows(JdbcClient.create(dataSource), schema.vendor, secrets)

    @Bean
    public fun eolentLegacySecretCheck(
        columns: ObjectProvider<SecretColumn>,
        rows: SecretColumnRows,
        secrets: SecretProtectorHolder,
    ): LegacySecretCheck = LegacySecretCheck(if (secrets.protector == null) emptyList() else columns.orderedStream().toList(), rows)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentSettingStore(
        dataSource: DataSource,
        schema: EolentSchema,
        clock: ObjectProvider<Clock>,
    ): SettingStore = JdbcSettingStore(JdbcClient.create(dataSource), schema.vendor, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(ModuleSet::class)
    public fun eolentSettings(
        modules: ModuleSet,
        store: SettingStore,
        clock: ObjectProvider<Clock>,
        secrets: SecretProtectorHolder,
    ): Settings =
        Settings(modules, store, clock.getIfAvailable { Clock.systemUTC() }, secrets = secrets.protector).also { settings ->
            settings.afterWrite = ::afterTransaction
        }

    private fun afterTransaction(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCompletion(status: Int) = action()
            },
        )
    }

    private fun requireCurrent(properties: SecretsProperties): String =
        checkNotNull(properties.currentKey?.takeIf { it.isNotBlank() }) { "Name the key new secrets use: eolent.secrets.current-key." }
}

/** `eolent.secrets.*`: the key ring of secret values (hub ADR 0020). */
@ConfigurationProperties("eolent.secrets")
public data class SecretsProperties(
    /** A folder of key files `<id>.key` (32 random bytes, base64), kept and backed up apart from the database. */
    val keysPath: Path? = null,
    /** The id of the key new values are written with. */
    val currentKey: String? = null,
    /**
     * Keys by id, base64, instead of a folder: for development and tests. Not `keys`: an environment variable
     * EOLENT_SECRETS_KEYS_PATH would also bind into a map of that name.
     */
    val inlineKeys: Map<String, String> = emptyMap(),
)

/** The deployment's [SecretProtector], or none when no key ring is configured. */
public class SecretProtectorHolder(
    public val protector: SecretProtector?,
)
