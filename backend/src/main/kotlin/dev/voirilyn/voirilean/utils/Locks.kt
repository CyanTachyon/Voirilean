@file:Suppress("unused")

package dev.voirilyn.voirilean.utils

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import kotlin.coroutines.CoroutineContext

class Locks<K> {
    private val data = hashMapOf<K, LockReference<K>>()
    private val mapLock = Any()

    companion object {
        private val queue = ReferenceQueue<Lock<*>>()

        init {
            Thread({
                while (true) {
                    val ref = runCatching { queue.remove() }.getOrNull() ?: continue
                    if (ref !is LockReference<*>) continue
                    synchronized(ref.locks.mapLock) {
                        if (ref.locks.data[ref.id] === ref) {
                            ref.locks.data.remove(ref.id)
                        }
                        ref.clear()
                    }
                }
            }, "voirilean-lock-cleaner").apply {
                isDaemon = true
                start()
            }
        }
    }

    private class Lock<K>(val locks: Locks<K>, val id: K) : ReentrantLock()
    private class LockReference<K>(lock: Lock<K>) : WeakReference<Lock<K>>(lock, queue) {
        val id = lock.id
        val locks = lock.locks
    }

    fun getLock(key: K): ReentrantLock = synchronized(mapLock) {
        data[key]?.get()?.let { return it }
        val newLock = Lock(this, key)
        data[key] = LockReference(newLock)
        return newLock
    }

    suspend fun <R> withLock(key: K, block: suspend () -> R): R =
        getLock(key).withLock { block() }

    suspend fun <R> tryWithLock(key: K, fail: suspend () -> R, block: suspend () -> R): R =
        getLock(key).tryWithLock(fail, block)
}

open class ReentrantLock {
    private data class LockContext(private val lock: ReentrantLock) :
        CoroutineContext.Element, CoroutineContext.Key<LockContext> {
        override val key: CoroutineContext.Key<LockContext> = this
        override fun equals(other: Any?): Boolean = lock === (other as? LockContext)?.lock
        override fun hashCode(): Int = System.identityHashCode(lock)
        override fun toString(): String = "LockContext($lock)"
    }

    private val mutex = Mutex()
    private val context = LockContext(this)
    val isLocked: Boolean get() = mutex.isLocked

    suspend fun <T> withLock(block: suspend () -> T): T {
        if (currentCoroutineContext()[context] != null) return block()
        return mutex.withLock {
            safeWithContext(context) { block() }
        }
    }

    suspend fun <R> tryWithLock(fail: suspend () -> R, block: suspend () -> R): R {
        if (currentCoroutineContext()[context] != null) return block()
        if (!mutex.tryLock()) return fail()
        try {
            return safeWithContext(context) { block() }
        } finally {
            mutex.unlock()
        }
    }
}

suspend fun <T> safeWithContext(
    context: CoroutineContext,
    block: suspend CoroutineScope.() -> T
): T {
    var res: Result<T>? = null
    val res1 = runCatching {
        withContext(context) {
            res = runCatching { block() }
            return@withContext res
        }
    }
    if (res != null) return res!!.getOrThrow()
    return res1.getOrThrow()!!.getOrThrow()
}
