@file:Suppress("unused")

package dev.voirilyn.voirilean.dataClass

import kotlinx.serialization.Serializable

@Serializable
data class Slice<T>(
    val totalSize: Long,
    val begin: Long,
    val count: Int,
    val list: List<T>,
) {
    constructor(totalSize: Long, begin: Long, list: List<T>) : this(totalSize, begin, list.size, list)

    companion object {
        fun <T> empty() = Slice<T>(0, 0, emptyList())
    }

    inline fun <R> map(transform: (T) -> R) = Slice(totalSize, begin, list.map(transform))
}
