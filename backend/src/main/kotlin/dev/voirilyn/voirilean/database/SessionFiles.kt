package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.SessionFileRecord
import dev.voirilyn.voirilean.dataClass.SessionId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList

class SessionFiles : SqlDao<SessionFiles.SessionFileTable>(SessionFileTable) {
    object SessionFileTable : Table("session_files") {
        val sessionId = sessionId("session_id").references(Sessions.SessionTable.id, onDelete = ReferenceOption.CASCADE)
        val path = varchar("path", 512)
        val blobSha256 = char("blob_sha256", 64).nullable()
        val size = long("size").default(0L)
        override val primaryKey = PrimaryKey(sessionId, path)
    }

    private fun deserialize(row: ResultRow) = SessionFileRecord(
        sessionId = row[SessionFileTable.sessionId],
        path = row[SessionFileTable.path],
        blobSha256 = row[SessionFileTable.blobSha256],
        size = row[SessionFileTable.size],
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
    ): SessionFileRecord = query {
        upsert(table.sessionId, table.path) {
            it[table.sessionId] = sessionId
            it[table.path] = path
            it[table.blobSha256] = blobSha256
            it[table.size] = size
        }
        SessionFileRecord(sessionId, path, blobSha256, size)
    }

    suspend fun deleteBySession(sessionId: SessionId): Int = query {
        deleteWhere { table.sessionId eq sessionId }
    }

    suspend fun deletePaths(sessionId: SessionId, paths: Collection<String>): Int {
        if (paths.isEmpty()) return 0
        return query {
            deleteWhere { (table.sessionId eq sessionId) and (table.path inList paths) }
        }
    }

    suspend fun listAllReferencedBlobs(): Set<String> = query {
        select(table.blobSha256)
            .withDistinct(true)
            .where { table.blobSha256.isNotNull() }
            .mapNotNull { it[table.blobSha256] }
            .toSet()
    }
}
