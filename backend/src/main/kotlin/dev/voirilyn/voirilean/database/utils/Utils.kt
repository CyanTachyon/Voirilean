package dev.voirilyn.voirilean.database.utils

import dev.voirilyn.voirilean.dataClass.Slice
import org.jetbrains.exposed.sql.Query
import org.jetbrains.exposed.sql.ResultRow

fun Query.asSlice(begin: Long, count: Int): Slice<ResultRow> {
    val total = this.copy().count()
    val rows = if (total == 0L || begin >= total || count <= 0) {
        emptyList()
    } else {
        this.limit(count).offset(begin).toList()
    }
    return Slice(total, begin, rows)
}

fun Query.single(): ResultRow = this.limit(1).toList().first()
fun Query.singleOrNull(): ResultRow? = this.limit(1).toList().firstOrNull()
