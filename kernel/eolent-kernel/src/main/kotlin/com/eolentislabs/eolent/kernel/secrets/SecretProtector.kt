package com.eolentislabs.eolent.kernel.secrets

/**
 * Encrypts secret values before they are stored (hub ADR 0020, `spec/settings.md` section 2): a secret setting's value
 * (the purpose is the setting's name) and a webhook subscription's signing secret (`Webhooks.Subscription`). The key of
 * each value is named in its protected form, so values written with an older key of the ring stay readable until they
 * are written again with the current one. No method puts a value into an exception message.
 */
public interface SecretProtector {
    /** The protected form of [value] for [purpose], with the current key. */
    public fun protect(
        purpose: String,
        value: String,
    ): String

    /**
     * The value of [protected] for [purpose].
     *
     * @throws SecretUnreadableException the key it names is not in the ring, or it was not protected for [purpose].
     */
    public fun unprotect(
        purpose: String,
        protected: String,
    ): String

    /** True when [protected] was written with a key that is not the current one: the re-encryption job writes it again. */
    public fun needsReencryption(protected: String): Boolean
}

/** A protected value that cannot be read. The message names the key, never the value. */
public class SecretUnreadableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
