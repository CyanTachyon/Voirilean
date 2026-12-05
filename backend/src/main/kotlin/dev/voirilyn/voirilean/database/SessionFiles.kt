package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.SessionId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

data class SessionFileRecord(
    val sessionId: SessionId,
    val path: String,
    val blobSha256: String?,
    val size: Long,
    val deleted: Boolean,
    val updatedAt: Instant,
)

class SessionFiles : SqlDao<SessionFiles.SessionFileTable>(SessionFileTable) {
    object SessionFileTable : Table("session_files") {
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id, onDelete = ReferenceOption.CASCADE).index()
        val path = varchar("path", 512)
        val blobSha256 = char("blob_sha256", 64).nullable()
        val size = long("size").default(0L)
        val deleted = bool("deleted").default(false)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(sessionId, path)
    }

    private fun deserialize(row: ResultRow) = SessionFileRecord(
        sessionId = row[SessionFileTable.sessionId],
        path = row[SessionFileTable.path],
        blobSha256 = row[SessionFileTable.blobSha256],
        size = row[SessionFileTable.size],
        deleted = row[SessionFileTable.deleted],
        updatedAt = row[SessionFileTable.updatedAt],
    )

    suspend fun listBySession(sessionId: SessionId): List<SessionFileRecord> = query {
        selectAll().where { table.sessionId eq sessionId }
            .orderBy(table.path to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun find(sessionId: SessionId, path: String): SessionFileRecord? = query {
        selectAll().where { (table.sessionId eq sessionId) and (table.path eq path) }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun upsert(
        sessionId: SessionId,
        path: String,
        blobSha256: String?,
        size: Long,
        deleted: Boolean,
    ): SessionFileRecord = query {
        val now = Clock.System.now()
        val updated = update({ (table.sessionId eq sessionId) and (table.path eq path) }) {
            it[table.blobSha256] = blobSha256
            it[table.size] = size
            it[table.deleted] = deleted
            it[table.updatedAt] = now
        }
        if (updated == 0) {
            insert {
                it[table.sessionId] = sessionId
                it[table.path] = path
                it[table.blobSha256] = blobSha256
                it[table.size] = size
                it[table.deleted] = deleted
                it[table.updatedAt] = now
            }
        }
        SessionFileRecord(sessionId, path, blobSha256, size, deleted, now)
    }

    suspend fun deleteBySession(sessionId: SessionId): Int = query {
        deleteWhere { table.sessionId eq sessionId }
    }

    suspend fun deletePaths(sessionId: SessionId, paths: Collection<String>): Int = query {
        if (paths.isEmpty()) return@query 0
        deleteWhere { (table.sessionId eq sessionId) and (table.path inList paths) }
    }

    suspend fun listAllReferencedBlobs(): Set<String> = query {
        select(table.blobSha256)
            .where { (table.deleted eq false) and table.blobSha256.isNotNull() }
            .mapNotNull { it[table.blobSha256] }
            .toSet()
    }
}
