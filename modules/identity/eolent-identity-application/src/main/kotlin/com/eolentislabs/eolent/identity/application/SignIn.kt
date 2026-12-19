package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A person's sign-in as the identity provider's token states it: [subject] is the provider's own id of the person. */
public data class SignIn(
    val issuer: String,
    val subject: String,
    val email: String? = null,
    val emailVerified: Boolean = false,
    val displayName: String? = null,
)

/**
 * What a sign-in found: [principalId] when the person may sign in; [knownPrincipalId] is the principal that exists for the
 * person even when it may not (a disabled one), so the answer can be remembered.
 */
public data class SignInResult(
    val principalId: UUID?,
    val knownPrincipalId: UUID? = principalId,
) {
    public companion object {
        /** The person has no way in. */
        public val REFUSED: SignInResult = SignInResult(null, null)
    }
}

/**
 * The former issuer of a deployment that changes its identity provider (hub ADR 0037, `spec/tokens.md` section 5b): users
 * bound to [issuer] move to the token's issuer and subject at their first sign-in, until [until]. [administrators] are the
 * addresses (trimmed, lower case) of the tenant administrators who may move.
 */
public data class FormerIssuer(
    val issuer: String,
    val until: java.time.Instant,
    val administrators: Set<String> = emptySet(),
) {
    /** Whether the rule is on at [now]. */
    public fun isOn(now: java.time.Instant): Boolean = now.isBefore(until)
}

/** The settings of sign-in that the use case reads. */
public data class SignInSettings(
    /** Whether a person who signs in with no invitation gets a user with no role (off: only invited people sign in). */
    val autoProvision: Boolean = false,
    /** The most users auto-provisioning creates per tenant per minute, counted by each instance. */
    val autoProvisionLimitPerMinute: Int = 60,
    /** How rarely the time of a user's last sign-in is written. */
    val lastSeenInterval: Duration = Duration.ofHours(1),
    /** The rule for a change of identity provider; null: off. */
    val formerIssuer: FormerIssuer? = null,
)

/** Limits how many users auto-provisioning creates per tenant per minute, in memory, per instance. */
public class AutoProvisionLimiter(
    private val limitPerMinute: Int,
    private val clock: Clock,
) {
    private data class Count(
        val minute: Long,
        val count: Int,
    )

    private val counts = ConcurrentHashMap<UUID, Count>()

    @Volatile
    private var currentMinute: Long = Long.MIN_VALUE

    /** Counts one more creation in [tenantId]; false when it is over the limit. */
    public fun tryAcquire(tenantId: UUID): Boolean {
        val minute = clock.instant().epochSecond / SECONDS_PER_MINUTE
        // Past minutes are forgotten once, when the minute changes, so the map holds the tenants of about one minute.
        if (minute != currentMinute) {
            synchronized(this) {
                if (minute != currentMinute) {
                    counts.entries.removeIf { it.value.minute != minute }
                    currentMinute = minute
                }
            }
        }
        val counted =
            counts.merge(tenantId, Count(minute, 1)) { old, _ ->
                if (old.minute ==
                    minute
                ) {
                    Count(minute, old.count + 1)
                } else {
                    Count(minute, 1)
                }
            }
        return checkNotNull(counted).count <= limitPerMinute
    }

    private companion object {
        const val SECONDS_PER_MINUTE = 60L
    }
}

/**
 * Remembers, per instance and for [duration], which principal a token's tenant, issuer and subject belong to and whether
 * it may sign in, so a request does not read the database to find its caller. A change of this instance (disabling a
 * user) drops the entry at once; another instance keeps it until it expires, which bounds how long a disabled user
 * stays in. A [duration] of zero remembers nothing.
 */
public class PrincipalCache(
    private val duration: Duration,
    private val clock: Clock,
) {
    /** What is remembered: the principal and whether it may sign in. */
    public data class Known(
        val principalId: UUID,
        val maySignIn: Boolean,
    )

    private data class Entry(
        val known: Known,
        val expiresAt: java.time.Instant,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    @Volatile
    private var changes: Long = 0

    /**
     * Changes whenever a principal is invalidated. A sign-in reads it before it reads the database and hands it to [put],
     * which then remembers nothing: otherwise an answer read before a disable could be written back after it.
     */
    public val version: Long get() = changes

    /** The number of entries (for tests and diagnostics). */
    public val size: Int get() = entries.size

    /** What is remembered for [key], or null. */
    public fun get(key: String): Known? = entries[key]?.takeIf { it.expiresAt.isAfter(clock.instant()) }?.known

    /** Remembers [known] for [key], unless a principal was invalidated since [readAt] (the [version] before the answer was read). */
    public fun put(
        key: String,
        known: Known,
        readAt: Long,
    ) {
        if (duration.isZero || readAt != version) return
        val now = clock.instant()
        if (entries.size >= MAX_ENTRIES) {
            entries.entries.removeIf { !it.value.expiresAt.isAfter(now) }
            if (entries.size >= MAX_ENTRIES) entries.clear()
        }
        entries[key] = Entry(known, now + duration)
        // An invalidation between the check above and the write is caught here.
        if (readAt != version) entries.remove(key)
    }

    /** Forgets what is remembered about [principalId]; call it after the change that concerns it has committed. */
    @Synchronized
    public fun invalidate(principalId: UUID) {
        changes++
        entries.entries.removeIf { it.value.known.principalId == principalId }
    }

    public companion object {
        /** The most entries kept; past it the expired ones are swept and, when that is not enough, all are dropped. */
        public const val MAX_ENTRIES: Int = 10_000

        /** The key of a token: its tenant (null for a host principal), issuer and subject. */
        public fun key(
            tenantId: UUID?,
            issuer: String,
            subject: String,
        ): String = "${tenantId ?: ""}|$issuer|$subject"
    }
}

/** The address of a person who has no verified one. */
public object PlaceholderAddress {
    /**
     * A hash of [issuer] and [subject] (both compared exactly, as providers do) at `no-email.invalid`, so two people of a
     * tenant never get the same one and it is never taken for a real address (`.invalid` is reserved).
     */
    public fun of(
        issuer: String,
        subject: String,
    ): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("$issuer\n$subject".toByteArray(Charsets.UTF_8))
        return HexFormat.of().formatHex(hash) + "@no-email.invalid"
    }

    /** The address a retired invitation gives up, so the person it merged into can take its own. */
    public fun merged(id: UUID): String = id.toString().replace("-", "") + "@merged.invalid"

    /** Whether [email] fits a stored address. */
    internal fun fits(email: String): Boolean = email.length <= Principal.EMAIL_LENGTH
}

/**
 * The reason a sign-in was refused, told in the log only: the caller's answer is the same `401` for every reason, so
 * nobody learns from it whether an address is known. One line per refused request, at info, with the reason, the issuer
 * string, the tenant id and the user id where a user exists; never an address, a subject, a name or a token.
 */
public object SignInRefusal {
    /** The reasons the code can tell apart; [code] is what the log line carries (the same words in every Eolent backend). */
    public enum class Reason(
        public val code: String,
    ) {
        /** The issuer or the subject is empty or longer than a stored column, so no user could be bound to it. */
        SUBJECT_UNUSABLE("subject-unusable"),

        /** No user is bound to the issuer and subject and no invitation or auto-provisioning lets the person in. */
        NO_USER("no-user"),

        /** The user is disabled. */
        USER_DISABLED("user-disabled"),

        /** The token has no address, or its issuer did not verify it, so no invitation could be found. */
        ADDRESS_NOT_VERIFIED("address-not-verified"),

        /** The address is the user's, who is bound to another issuer than the token's, and no former-issuer rule applies. */
        OTHER_ISSUER("other-issuer"),

        /**
         * The address belongs to another user (the one the log names) whose sign-in is not this token's, and that user is
         * bound to another subject of the same issuer. In `bind()` a holder of another issuer is `other-issuer` (or a
         * former-issuer reason, see [whyNotMoved]). In `provision()` every other holder is this reason, whatever its
         * issuer, and it is reached only on a race, because `bind()` takes every verified holder of the address first:
         * the holder was created by a parallel request between the two reads.
         */
        ADDRESS_TAKEN("address-taken"),

        /** The former-issuer rule is configured but its end date has passed (the user is bound to the former issuer). */
        FORMER_ISSUER_UNTIL_PASSED("former-issuer-until-passed"),

        /** The former-issuer rule is on, and the user holding the address is not bound to exactly the former issuer. */
        FORMER_ISSUER_NOT_BOUND("former-issuer-not-bound"),

        /** The former-issuer rule is on, the user is bound to the former issuer and is a tenant administrator not on the list. */
        FORMER_ISSUER_ADMINISTRATOR_NOT_LISTED("former-issuer-administrator-not-listed"),

        /** The former-issuer rule is on, the user is bound to the former issuer, but is not active (disabled). */
        FORMER_ISSUER_USER_NOT_ACTIVE("former-issuer-user-not-active"),
    }

    /** A refusal: its [reason] and the [userId] of the user the person was refused for, where one exists. */
    public data class Refusal(
        val reason: Reason,
        val userId: UUID? = null,
    )

    /** Writes the line for [refusal] to [logger]: `Sign-in refused: reason=... issuer=... tenant=... user=...`, `-` where unknown. */
    public fun log(
        logger: System.Logger,
        refusal: Refusal,
        issuer: String,
        tenantId: UUID?,
    ) {
        if (!logger.isLoggable(System.Logger.Level.INFO)) return
        logger.log(
            System.Logger.Level.INFO,
            "Sign-in refused: reason=${refusal.reason.code} issuer=${issuer.take(
                Principal.ISSUER_LENGTH,
            ).ifEmpty { "-" }} tenant=${tenantId ?: "-"} user=${refusal.userId ?: "-"}",
        )
    }

    /**
     * Why [user], who holds the address of the token and could not be moved, has no way in for [signIn] (read after the
     * rule of hub `spec/tokens.md` section 5b said no): conditions 4, 3 and 5 for a user of the former issuer in the
     * order the rule lists them, otherwise the state of the user. Condition 2 (the address is the user's) always holds,
     * as the user is found by it, so it has no reason.
     */
    internal fun whyNotMoved(
        user: Principal,
        signIn: SignIn,
        former: FormerIssuer?,
        now: java.time.Instant,
    ): Reason {
        val on = former?.isOn(now) == true
        return when {
            former != null && user.issuer == former.issuer && user.subject != null -> {
                when {
                    !on -> Reason.FORMER_ISSUER_UNTIL_PASSED
                    user.status != PrincipalStatus.ACTIVE -> Reason.FORMER_ISSUER_USER_NOT_ACTIVE
                    else -> Reason.FORMER_ISSUER_ADMINISTRATOR_NOT_LISTED
                }
            }

            user.status == PrincipalStatus.DISABLED -> {
                Reason.USER_DISABLED
            }

            // The same issuer, another subject: a second account of the issuer with the address of this user.
            user.issuer == signIn.issuer -> {
                Reason.ADDRESS_TAKEN
            }

            on -> {
                Reason.FORMER_ISSUER_NOT_BOUND
            }

            else -> {
                Reason.OTHER_ISSUER
            }
        }
    }
}
