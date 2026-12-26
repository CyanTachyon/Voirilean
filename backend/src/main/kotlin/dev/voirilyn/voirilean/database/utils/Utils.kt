package dev.voirilyn.voirilean.database.utils

import dev.voirilyn.voirilean.dataClass.Slice
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.like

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

fun likePattern(rawQuery: String?): String? =
    rawQuery?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ?.let { "%${it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%" }

fun Expression<*>.lowerTextLike(pattern: String): Op<Boolean> =
    this.castTo(TextColumnType()).lowerCase() like pattern
