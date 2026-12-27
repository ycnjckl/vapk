package com.vapk.core.probe

import java.util.concurrent.locks.ReentrantLock

/**
 * Serializes temporary probe-core lifetimes (screening/bootstrap/slot/deep/exit-region) across
 * the process so two probe pools never overlap their download phases or port allocation.
 */
object ProbeCoreMutex {
    private val lock = ReentrantLock(true)

    fun acquire() {
        lock.lock()
    }

    fun release() {
        if (lock.isHeldByCurrentThread) lock.unlock()
    }

    /** Try to acquire briefly without blocking a UI/main thread indefinitely. */
    fun tryWithLock(timeoutMs: Long = 150L, block: () -> Unit): Boolean {
        val acquired = runCatching { lock.tryLock(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!acquired) return false
        try {
            block()
        } finally {
            runCatching { lock.unlock() }
        }
        return true
    }

    fun <T> withLock(block: () -> T): T {
        acquire()
        return try {
            block()
        } finally {
            release()
        }
    }
}
