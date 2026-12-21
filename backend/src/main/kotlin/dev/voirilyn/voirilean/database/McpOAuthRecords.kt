package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.UserId
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

data class McpOAuthRecord(
    val kind: String,
    val keyHash: String,
    val clientId: String,
    val userId: UserId?,
    val subject: String?,
    val expiresAt: Instant,
    val payloadJson: String,
)

class McpOAuthRecords : SqlDao<McpOAuthRecords.McpOAuthRecordTable>(McpOAuthRecordTable) {
    object McpOAuthRecordTable : Table("mcp_oauth_records") {
        val kind = varchar("kind", 32)
        val keyHash = varchar("key_hash", 64)
        val clientId = varchar("client_id", 128).index()
        val userId = userId("user_id")
            .references(Users.UserTable.id, onDelete = ReferenceOption.CASCADE)
            .nullable()
            .index()
        val subject = varchar("subject", 96).nullable().index()
        val expiresAt = timestamp("expires_at").index()
        val payloadJson = text("payload_json")

        override val primaryKey = PrimaryKey(kind, keyHash)
    }

    private fun deserialize(row: ResultRow): McpOAuthRecord = McpOAuthRecord(
        kind = row[McpOAuthRecordTable.kind],
        keyHash = row[McpOAuthRecordTable.keyHash],
        clientId = row[McpOAuthRecordTable.clientId],
        userId = row[McpOAuthRecordTable.userId],
        subject = row[McpOAuthRecordTable.subject],
        expiresAt = row[McpOAuthRecordTable.expiresAt],
        payloadJson = row[McpOAuthRecordTable.payloadJson],
    )

    suspend fun put(
        kind: String,
        keyHash: String,
        clientId: String,
        userId: UserId?,
        subject: String?,
        expiresAt: Instant,
        payloadJson: String,
    ) = query {
        deleteWhere { (table.kind eq kind) and (table.keyHash eq keyHash) }
        insert {
            it[table.kind] = kind
            it[table.keyHash] = keyHash
            it[table.clientId] = clientId
            it[table.userId] = userId
            it[table.subject] = subject
            it[table.expiresAt] = expiresAt
            it[table.payloadJson] = payloadJson
        }
        Unit
    }

    suspend fun getValid(
        kind: String,
        keyHash: String,
        now: Instant = Clock.System.now(),
    ): McpOAuthRecord? = query {
        selectAll()
            .where { (table.kind eq kind) and (table.keyHash eq keyHash) and (table.expiresAt greater now) }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun consumeValid(
        kind: String,
        keyHash: String,
        now: Instant = Clock.System.now(),
    ): McpOAuthRecord? = query {
        val row = selectAll()
            .where { (table.kind eq kind) and (table.keyHash eq keyHash) and (table.expiresAt greater now) }
            .forUpdate()
            .singleOrNull()
            ?.let(::deserialize)
            ?: return@query null
        deleteWhere { (table.kind eq kind) and (table.keyHash eq keyHash) }
        row
    }

    suspend fun extendClientExpiry(clientId: String, newExpiresAt: Instant): Boolean = query {
        update({ (table.kind eq KIND_CLIENT) and (table.clientId eq clientId) }) {
            it[table.expiresAt] = newExpiresAt
        } > 0
    }

    suspend fun countValidByKind(kind: String, now: Instant = Clock.System.now()): Long = query {
        selectAll()
            .where { (table.kind eq kind) and (table.expiresAt greater now) }
            .count()
    }

    suspend fun revokeByKeys(clientId: String, kinds: Collection<String>, keyHashes: Collection<String>): Int {
        if (kinds.isEmpty() || keyHashes.isEmpty()) return 0
        return query {
            deleteWhere {
                (table.clientId eq clientId) and
                    (table.kind inList kinds.toList()) and
                    (table.keyHash inList keyHashes.toList())
            }
        }
    }

    suspend fun revokeBySubject(clientId: String, kinds: Collection<String>, subject: String): Int {
        if (kinds.isEmpty()) return 0
        return query {
            deleteWhere {
                (table.clientId eq clientId) and
                    (table.kind inList kinds.toList()) and
                    (table.subject eq subject)
            }
        }
    }

    suspend fun revokeByUser(userId: UserId): Int = query {
        deleteWhere { table.userId eq userId }
    }

    suspend fun purgeExpired(now: Instant = Clock.System.now()): Int = query {
        deleteWhere { table.expiresAt lessEq now }
    }

    companion object {
        const val KIND_CLIENT = "client"
        const val KIND_PENDING = "pending"
        const val KIND_CODE = "code"
        const val KIND_ACCESS = "access"
        const val KIND_REFRESH = "refresh"
    }
}
