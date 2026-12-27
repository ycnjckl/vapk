package com.vapk.core.probe

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Cooperative cancellation handle shared by core probe requests and platform adapters. */
class CancellationSignal {
    private val cancelled = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    val isCancelled: Boolean
        get() = cancelled.get()

    fun onCancel(action: () -> Unit) {
        if (cancelled.get()) {
            runCatching { action() }
            return
        }
        listeners.add(action)
        if (cancelled.get()) {
            listeners.remove(action)
            runCatching { action() }
        }
    }

    fun remove(action: () -> Unit) {
        listeners.remove(action)
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        for (listener in listeners) runCatching { listener() }
        listeners.clear()
    }

    @Throws(ProbeCancelledException::class)
    fun throwIfCancelled() {
        if (cancelled.get()) throw ProbeCancelledException()
    }
}

class ProbeCancelledException(message: String = "probe cancelled") : IOException(message)
