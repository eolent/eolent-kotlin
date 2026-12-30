package com.eolentislabs.eolent.kernel.persistence

/**
 * A condition of the data layer before the application takes traffic, for example that the tables it did not make are as
 * its classes say. The web layer asks every one for `/health/ready`. It blocks.
 */
public fun interface DataReadiness {
    /** Whether the data is ready; the implementation logs why it is not, which never leaves the host. */
    public fun isReady(): Boolean
}
