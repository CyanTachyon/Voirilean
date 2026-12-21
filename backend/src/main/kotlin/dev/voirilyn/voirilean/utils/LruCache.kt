package dev.voirilyn.voirilean.utils

/**
 * Synchronized access-order LRU cache backed by [LinkedHashMap].
 * [getOrPut] invokes [compute] outside the monitor so slow I/O or parsing does not block concurrent readers.
 */
class LruCache<K, V>(
    private val maxEntries: Int,
    initialCapacity: Int = minOf(maxEntries, 256).coerceAtLeast(16),
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive: $maxEntries" }
    }

    private val map = object : LinkedHashMap<K, V>(initialCapacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    operator fun get(key: K): V? = map[key]

    @Synchronized
    operator fun set(key: K, value: V) {
        map[key] = value
    }

    @Synchronized
    fun <R> withLock(block: (MutableMap<K, V>) -> R): R = block(map)

    inline fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val value = compute()
        return withLock { m ->
            m[key] ?: value.also { m[key] = it }
        }
    }
}
