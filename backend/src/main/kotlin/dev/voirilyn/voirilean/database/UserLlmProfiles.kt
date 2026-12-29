package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.statements.UpdateBuilder
import java.util.UUID

class UserLlmProfiles : SqlDao<UserLlmProfiles.UserLlmProfileTable>(UserLlmProfileTable) {
    object UserLlmProfileTable : Table("user_llm_profiles") {
        val id = varchar("id", 36)
        val userId = userId("user_id").references(Users.UserTable.id)
        val name = varchar("name", 64)
        val provider = varchar("provider", 48)
        val authType = enumerationByName<LlmAuthType>("auth_type", 16).default(LlmAuthType.API_KEY)
        val baseUrl = varchar("base_url", 512).nullable()
        val userAgent = varchar("user_agent", 256).nullable()
        val apiKeyEnc = text("api_key_enc")
        val keyHint = varchar("key_hint", 48)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init { index("ix_user_llm_profiles_user", false, userId) }
    }

    private fun deserialize(r: ResultRow) = UserLlmProfileRecord(
        r[table.id], r[table.userId], r[table.name], r[table.provider], r[table.authType], r[table.baseUrl],
        r[table.userAgent], r[table.apiKeyEnc], r[table.keyHint], r[table.createdAt], r[table.updatedAt],
    )

    private fun UpdateBuilder<*>.writeFields(
        name: String, provider: String, authType: LlmAuthType, baseUrl: String?, userAgent: String?, apiKeyEnc: String, keyHint: String,
    ) {
        this[table.name] = name; this[table.provider] = provider; this[table.authType] = authType
        this[table.baseUrl] = baseUrl; this[table.userAgent] = userAgent; this[table.apiKeyEnc] = apiKeyEnc; this[table.keyHint] = keyHint
    }

    suspend fun listByUser(userId: UserId): List<UserLlmProfileRecord> = query {
        selectAll().where { table.userId eq userId }.orderBy(table.createdAt to SortOrder.ASC, table.id to SortOrder.ASC).map(::deserialize)
    }

    suspend fun findById(id: String): UserLlmProfileRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByIds(ids: Collection<String>): Map<String, UserLlmProfileRecord> =
        if (ids.isEmpty()) emptyMap() else query {
            selectAll().where { table.id inList ids.distinct() }.associate { it[table.id] to deserialize(it) }
        }

    suspend fun create(
        userId: UserId, name: String, provider: String, authType: LlmAuthType, baseUrl: String?, userAgent: String?,
        apiKeyEnc: String, keyHint: String,
    ): UserLlmProfileRecord = query {
        val now = Clock.System.now()
        val id = UUID.randomUUID().toString()
        insert {
            it[table.id] = id; it[table.userId] = userId; it[table.createdAt] = now; it[table.updatedAt] = now
            it.writeFields(name, provider, authType, baseUrl, userAgent, apiKeyEnc, keyHint)
        }
        UserLlmProfileRecord(id, userId, name, provider, authType, baseUrl, userAgent, apiKeyEnc, keyHint, now, now)
    }

    suspend fun update(
        id: String, name: String, provider: String, authType: LlmAuthType, baseUrl: String?, userAgent: String?,
        apiKeyEnc: String, keyHint: String,
    ): UserLlmProfileRecord? = query {
        val count = update({ table.id eq id }) {
            it.writeFields(name, provider, authType, baseUrl, userAgent, apiKeyEnc, keyHint)
            it[table.updatedAt] = Clock.System.now()
        }
        if (count == 0) null else selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateCredential(id: String, apiKeyEnc: String): Boolean = query {
        update({ table.id eq id }) { it[table.apiKeyEnc] = apiKeyEnc; it[table.updatedAt] = Clock.System.now() } > 0
    }

    suspend fun deleteById(id: String): Boolean = query { deleteWhere { table.id eq id } > 0 }
}
