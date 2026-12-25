package com.eolentislabs.eolent.mail.application

import com.eolentislabs.eolent.kernel.mail.MailAttachment
import com.eolentislabs.eolent.kernel.mail.MailLimits
import com.eolentislabs.eolent.kernel.settings.SettingContext
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.Settings
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Where a queued message is (hub `spec/mail.md` sections 3 and 4). */
public enum class MailStatus(
    public val code: String,
) {
    /** Waiting for its first or next attempt. */
    PENDING("pending"),

    /** An instance holds it for an attempt. */
    SENDING("sending"),

    /** The relay accepted it. */
    SENT("sent"),

    /** It ended without being sent. */
    FAILED("failed"),
    ;

    public companion object {
        public fun of(code: String): MailStatus = entries.first { it.code == code }
    }
}

/** The closed list of reasons a message ends as failed (`spec/mail.md` section 5). A reason names a class of failure, never an address. */
public object MailFailure {
    public const val RELAY_UNAVAILABLE: String = "relay-unavailable"
    public const val REJECTED: String = "rejected"
    public const val NOT_CONFIGURED: String = "not-configured"
    public const val REFUSED_ADDRESS: String = "refused-address"
    public const val TLS_REQUIRED: String = "tls-required"
}

/** The names of the module's settings (`spec/mail.md` section 2). */
public object MailSettings {
    public const val HOST: String = "Mail.Smtp.Host"
    public const val PORT: String = "Mail.Smtp.Port"
    public const val SECURITY: String = "Mail.Smtp.Security"
    public const val USER: String = "Mail.Smtp.User"
    public const val PASSWORD: String = "Mail.Smtp.Password"
    public const val SENDER_ADDRESS: String = "Mail.Sender.Address"
    public const val SENDER_NAME: String = "Mail.Sender.Name"
    public const val TENANT_DOMAINS: String = "Mail.Sender.TenantDomains"
}

/** The delivery rules (`eolent.mail.*`). */
public data class MailOptions(
    /** The limit of one delivery attempt (connect, STARTTLS, login, send). */
    val sendTimeout: Duration = Duration.ofSeconds(DEFAULT_SEND_SECONDS),
    /** The wait after the first failed attempt; it doubles. */
    val retryDelay: Duration = Duration.ofSeconds(DEFAULT_RETRY_SECONDS),
    /** The longest wait between attempts. */
    val maxRetryDelay: Duration = Duration.ofHours(1),
    /** A message whose attempts failed this many times ends as failed. */
    val maxAttempts: Int = DEFAULT_ATTEMPTS,
    /** How many messages are sent at once on this instance. */
    val maxConcurrentSends: Int = DEFAULT_CONCURRENT,
    /** How long an ended message (and so its key) is kept; at least 7 days, the time a key is kept (`spec/mail.md` section 3). */
    val retention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
) {
    init {
        require(retention >= Duration.ofDays(MIN_RETENTION_DAYS)) {
            "eolent.mail.retention must be at least 7 days: a key is kept at least that long."
        }
        require(
            !sendTimeout.isZero && !sendTimeout.isNegative && !retryDelay.isZero && !retryDelay.isNegative && maxRetryDelay >= retryDelay &&
                maxAttempts >= 1 && maxConcurrentSends >= 1,
        ) {
            "The eolent.mail values need positive durations, a maximum retry delay at least the first, at least one attempt " +
                "and one send at once."
        }
    }

    /** The wait after [failedAttempts] failed attempts (the first wait is [retryDelay]; it doubles up to [maxRetryDelay]). */
    public fun retryAfter(failedAttempts: Int): Duration {
        val doubled = retryDelay.toMillis().toDouble() * Math.pow(2.0, minOf(failedAttempts, MAX_DOUBLINGS).toDouble())
        return Duration.ofMillis(minOf(maxRetryDelay.toMillis().toDouble(), doubled).toLong())
    }

    private companion object {
        const val DEFAULT_SEND_SECONDS = 30L
        const val DEFAULT_RETRY_SECONDS = 30L
        const val DEFAULT_ATTEMPTS = 10
        const val DEFAULT_CONCURRENT = 4
        const val DEFAULT_RETENTION_DAYS = 30L
        const val MIN_RETENTION_DAYS = 7L
        const val MAX_DOUBLINGS = 20
    }
}

/** How the relay is reached; the password never appears in [toString]. */
public class SmtpSettings(
    public val host: String,
    public val port: Int,
    /** True for STARTTLS; false for an unencrypted connection (development only). */
    public val startTls: Boolean,
    public val user: String?,
    public val password: String?,
) {
    override fun toString(): String = "$host:$port"
}

/** A message ready for the transport. [messageId] has no angle brackets. */
public class OutgoingMail(
    public val messageId: String,
    public val fromAddress: String,
    public val fromName: String?,
    public val to: List<String>,
    public val subject: String,
    public val text: String,
    public val html: String?,
    public val replyTo: String?,
    public val cc: List<String> = emptyList(),
    public val bcc: List<String> = emptyList(),
    public val attachments: List<MailAttachment> = emptyList(),
) {
    // Never the addresses, subject or bodies.
    override fun toString(): String = "OutgoingMail($messageId)"
}

/** The outcome of one delivery attempt: [reason] is a code of [MailFailure] when it was not sent. */
public class MailSendResult private constructor(
    public val sent: Boolean,
    public val permanent: Boolean,
    public val reason: String?,
) {
    public companion object {
        public val OK: MailSendResult = MailSendResult(true, false, null)

        /** A failure that may pass. */
        public fun temporary(reason: String): MailSendResult = MailSendResult(false, false, reason)

        /** A failure that will not pass. */
        public fun permanently(reason: String): MailSendResult = MailSendResult(false, true, reason)
    }
}

/**
 * Sends one message to the relay: the only code of the module that opens an SMTP connection (hub ADR 0027 rule R1). It never
 * throws for a delivery failure and never puts an address, subject or body into an exception message or a log.
 */
public fun interface MailTransport {
    public fun send(
        mail: OutgoingMail,
        smtp: SmtpSettings,
    ): MailSendResult
}

/** The settings that apply to one message: the relay and the sender. */
public class ResolvedMail(
    public val smtp: SmtpSettings,
    public val fromAddress: String,
    public val fromName: String?,
)

/** What [MailSettingsResolver.resolve] found: the settings, or the reason mail cannot be sent. */
public class MailResolution(
    public val mail: ResolvedMail?,
    public val failure: String?,
)

/**
 * Reads the module's settings for a tenant (or the host) and applies the rules of `spec/mail.md` section 2: the relay is the
 * operator's (global level only), a tenant's sender address applies only in a domain of `Mail.Sender.TenantDomains`, and
 * `Mail.Smtp.Security` `none` is refused unless [allowUnencrypted] (development).
 */
public class MailSettingsResolver(
    private val settings: Settings,
    private val allowUnencrypted: Boolean,
    private val onTenantSenderIgnored: (UUID) -> Unit = {},
) {
    public fun resolve(tenantId: UUID?): MailResolution {
        val global = SettingContext(null)
        val host = settings.string(MailSettings.HOST, global).trim()
        if (host.isEmpty()) return fail(MailFailure.NOT_CONFIGURED)
        val security = settings.string(MailSettings.SECURITY, global).trim().lowercase()
        if (security != "starttls" && security != "none") return fail(MailFailure.TLS_REQUIRED)
        if (security == "none" && !allowUnencrypted) return fail(MailFailure.TLS_REQUIRED)
        val port = settings.long(MailSettings.PORT, global).toInt()
        val user = settings.string(MailSettings.USER, global).trim()
        val password = if (user.isEmpty()) null else settings.secret(MailSettings.PASSWORD, global)

        val tenant = tenantId?.let { SettingContext(it) } ?: global
        var address = settings.string(MailSettings.SENDER_ADDRESS, tenant).trim()
        var name = settings.string(MailSettings.SENDER_NAME, tenant).trim()
        if (tenantId != null && address.isNotEmpty() && !tenantMayUse(address, global)) {
            // The tenant's own address is outside the operator's list, or the list is empty: the global value applies.
            val fromGlobal = settings.valueAt(MailSettings.SENDER_ADDRESS, SettingLevel.GLOBAL, global).text()
            if (fromGlobal != address) {
                onTenantSenderIgnored(tenantId)
                address = fromGlobal
                name = settings.valueAt(MailSettings.SENDER_NAME, SettingLevel.GLOBAL, global).text()
            }
        }
        if (!MailLimits.isAddress(address)) return fail(MailFailure.NOT_CONFIGURED)
        return MailResolution(
            ResolvedMail(SmtpSettings(host, port, security == "starttls", user.ifEmpty { null }, password), address, name.ifEmpty { null }),
            null,
        )
    }

    private fun tenantMayUse(
        address: String,
        global: SettingContext,
    ): Boolean {
        val at = address.lastIndexOf('@')
        if (at < 0) return false
        val domain = address.substring(at + 1)
        return settings
            .string(MailSettings.TENANT_DOMAINS, global)
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { it.equals(domain, ignoreCase = true) }
    }

    private fun com.eolentislabs.eolent.kernel.manifest.ManifestValue?.text(): String =
        (this as? com.eolentislabs.eolent.kernel.manifest.ManifestValue.Text)?.value?.trim().orEmpty()

    private fun fail(reason: String) = MailResolution(null, reason)
}

/**
 * The `Message-Id` of a queued message: a one-way hash of the tenant and the key, so the key never reaches a header and a
 * repeat is the same message.
 */
public object MessageIds {
    private const val ID_BYTES = 16

    /** The id, without angle brackets, for a message queued under [key] in [tenantKey] (the nil UUID for the host) from [fromAddress]. */
    public fun of(
        tenantKey: UUID,
        key: String,
        fromAddress: String,
    ): String {
        val digest =
            MessageDigest
                .getInstance(
                    "SHA-256",
                ).digest("${tenantKey.toString().replace("-", "")}|$key".toByteArray(Charsets.UTF_8))
        val domain = fromAddress.substringAfterLast('@')
        return digest.copyOf(ID_BYTES).joinToString("") { "%02x".format(it) } + "@" + domain
    }
}

/** The nil UUID that stands for the host in the message table's tenant key. */
public val HOST_TENANT_KEY: UUID = UUID(0, 0)

/** A message as the table holds it. The fields that hold content are null once the message has ended. */
public class StoredMail(
    public val id: UUID,
    public val tenantKey: UUID,
    public val key: String,
    public val recipients: List<String>?,
    public val subject: String?,
    public val text: String?,
    public val html: String?,
    public val replyTo: String?,
    public val status: MailStatus,
    public val attempts: Int,
    public val recipientCount: Int,
    public val nextAttemptAt: Instant,
    public val cc: List<String>? = emptyList(),
    public val bcc: List<String>? = emptyList(),
    /** How many files the message has; [attachments] is filled only when a message is added. */
    public val attachmentCount: Int = 0,
    public val attachments: List<MailAttachment> = emptyList(),
) {
    public val tenantId: UUID? get() = tenantKey.takeIf { it != HOST_TENANT_KEY }
}

/** The message table's port. Every change of an attempt is a conditional update on the row's status and attempts. */
public interface MailStore {
    /** Adds [mail] in the current transaction; false when its (tenant, key) is already there, and nothing is added. */
    public fun add(
        mail: StoredMail,
        createdAt: Instant,
    ): Boolean

    /** The messages due at [now] (pending whose time has come, sending whose hold has run out), oldest first. */
    public fun due(
        now: Instant,
        limit: Int,
    ): List<StoredMail>

    /** The files of the message [id], in order; empty once it has ended. */
    public fun attachments(id: UUID): List<MailAttachment>

    /** Holds [mail] until [holdUntil] for an attempt; false when another instance took it first. */
    public fun take(
        mail: StoredMail,
        holdUntil: Instant,
    ): Boolean

    /** Puts a held message back to pending for a later attempt; false when it is no longer held by this attempt. */
    public fun retryLater(
        mail: StoredMail,
        reason: String,
        next: Instant,
    ): Boolean

    /** Ends a held message as [status], erasing its recipients, subject, bodies and files; false when it is no longer held. */
    public fun end(
        mail: StoredMail,
        status: MailStatus,
        reason: String?,
        ended: Instant,
    ): Boolean

    /** Deletes at most [batch] messages that ended before [before]; returns how many. */
    public fun prune(
        before: Instant,
        batch: Int,
    ): Int
}
