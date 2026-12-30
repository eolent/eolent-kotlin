package com.eolentislabs.eolent.kernel.persistence

/**
 * What a transaction cannot undo, such as content written to a store, registers here how to undo it, so that a batch
 * ([UnitOfWork.runBatch]) that rolls back an item or everything leaves nothing behind. Per thread; outside a batch
 * nothing is registered.
 */
public object BatchRollback {
    private val current = ThreadLocal<MutableList<() -> Unit>?>()

    /**
     * Registers [undo] for the batch of this thread; it runs when the item or the batch is rolled back. It must not throw
     * for what it cannot undo.
     */
    public fun register(undo: () -> Unit) {
        current.get()?.add(undo)
    }

    /** For an implementation of the batch: [undos] collects what [work] registers. */
    public fun <T> collecting(
        undos: MutableList<() -> Unit>,
        work: () -> T,
    ): T {
        val previous = current.get()
        current.set(undos)
        try {
            return work()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}
