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

    fun <T> withLock(block: () -> T): T {
        acquire()
        return try {
            block()
        } finally {
            release()
        }
    }
}
