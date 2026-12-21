package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.JwtAuth
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataClass.Slice
import dev.voirilyn.voirilean.database.utils.asSlice
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

class Users : SqlDao<Users.UserTable>(UserTable) {
    private val mcpTokenRandom = SecureRandom()

    private fun generateMcpToken(): String {
        val bytes = ByteArray(32)
        mcpTokenRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    object UserTable : IdTable<UserId>("users") {
        override val id = userId("id").autoIncrement().entityId()
        val username = varchar("username", 64).uniqueIndex()
        val displayName = varchar("display_name", 128)
        val email = varchar("email", 255).nullable().uniqueIndex()
        val passwordHash = text("password_hash")
        val permission = enumerationByName<Permission>("permission", 16).default(Permission.USER)
        val canCreateProject = bool("can_create_project").default(false)
        val workUuid = uuid("work_uuid").uniqueIndex()
        val mcpToken = varchar("mcp_token", 64).nullable().uniqueIndex()
        val disabled = bool("disabled").default(false)
        val lastPasswordChange = timestamp("last_password_change").defaultExpression(CurrentTimestamp)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = UserRecord(
        id = row[UserTable.id].value,
        username = row[UserTable.username],
        displayName = row[UserTable.displayName],
        email = row[UserTable.email],
        passwordHash = row[UserTable.passwordHash],
        permission = row[UserTable.permission],
        canCreateProject = row[UserTable.canCreateProject],
        workUuid = row[UserTable.workUuid].toString(),
        mcpToken = row[UserTable.mcpToken],
        disabled = row[UserTable.disabled],
        lastPasswordChange = row[UserTable.lastPasswordChange],
        createdAt = row[UserTable.createdAt],
    )

    suspend fun createUser(
        username: String,
        displayName: String,
        email: String?,
        password: String,
        permission: Permission = Permission.USER,
        canCreateProject: Boolean = permission == Permission.ADMIN,
    ): UserRecord {
        val hashed = withContext(Dispatchers.Default) { JwtAuth.encryptPassword(password) }
        return query {
            val now = kotlinx.datetime.Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
            val uuid = UUID.randomUUID()
            val token = generateMcpToken()
            val newId = insertAndGetId {
                it[table.username] = username
                it[table.displayName] = displayName
                it[table.email] = email
                it[table.passwordHash] = hashed
                it[table.permission] = permission
                it[table.canCreateProject] = canCreateProject
                it[table.workUuid] = uuid
                it[table.mcpToken] = token
                it[table.disabled] = false
                it[table.lastPasswordChange] = now
                it[table.createdAt] = now
            }.value
            UserRecord(
                id = newId,
                username = username,
                displayName = displayName,
                email = email,
                passwordHash = hashed,
                permission = permission,
                canCreateProject = canCreateProject,
                workUuid = uuid.toString(),
                mcpToken = token,
                disabled = false,
                lastPasswordChange = now,
                createdAt = now,
            )
        }
    }

    suspend fun findById(id: UserId): UserRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByIds(ids: Collection<UserId>): Map<UserId, UserRecord> {
        if (ids.isEmpty()) return emptyMap()
        return query {
            selectAll().where { table.id inList ids.toList() }.associate {
                val rec = deserialize(it)
                rec.id to rec
            }
        }
    }

    suspend fun findByUsername(username: String): UserRecord? = query {
        selectAll().where { table.username eq username }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByEmail(email: String): UserRecord? = query {
        selectAll().where { table.email eq email }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByWorkUuid(workUuid: String): UserRecord? {
        val parsed = runCatching { UUID.fromString(workUuid) }.getOrNull() ?: return null
        return query {
            selectAll().where { table.workUuid eq parsed }.singleOrNull()?.let(::deserialize)
        }
    }

    suspend fun changePassword(userId: UserId, newPassword: String): Boolean {
        val hashed = withContext(Dispatchers.Default) { JwtAuth.encryptPassword(newPassword) }
        return query {
            val now = kotlinx.datetime.Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
            update({ table.id eq userId }) {
                it[table.passwordHash] = hashed
                it[table.lastPasswordChange] = now
            } > 0
        }
    }

    suspend fun resetWorkUuid(userId: UserId): String = query {
        val uuid = UUID.randomUUID()
        update({ table.id eq userId }) {
            it[table.workUuid] = uuid
        }
        uuid.toString()
    }

    suspend fun findByMcpToken(token: String): UserRecord? {
        val trimmed = token.trim()
        if (trimmed.length !in 32..64) return null
        return query {
            selectAll().where { table.mcpToken eq trimmed }.singleOrNull()?.let(::deserialize)
        }
    }

    suspend fun ensureMcpToken(userId: UserId): String = query {
        val existing = select(table.mcpToken)
            .where { table.id eq userId }
            .forUpdate()
            .singleOrNull()
            ?.get(table.mcpToken)
        if (!existing.isNullOrBlank()) return@query existing
        val token = generateMcpToken()
        update({ table.id eq userId }) {
            it[table.mcpToken] = token
        }
        token
    }

    suspend fun resetMcpToken(userId: UserId): String = query {
        val token = generateMcpToken()
        update({ table.id eq userId }) {
            it[table.mcpToken] = token
        }
        token
    }

    suspend fun updatePermission(userId: UserId, permission: Permission): Boolean = query {
        update({ table.id eq userId }) {
            it[table.permission] = permission
        } > 0
    }

    suspend fun updateUserAdmin(
        userId: UserId,
        permission: Permission?,
        disabled: Boolean?,
        canCreateProject: Boolean? = null,
    ): UserRecord? = query {
        val hasChange = permission != null ||
            disabled != null ||
            canCreateProject != null
        if (hasChange) {
            update({ table.id eq userId }) {
                if (permission != null) it[table.permission] = permission
                if (disabled != null) it[table.disabled] = disabled
                if (canCreateProject != null) it[table.canCreateProject] = canCreateProject
            }
        }
        selectAll().where { table.id eq userId }.singleOrNull()?.let(::deserialize)
    }

    suspend fun countAdmins(): Long = query {
        selectAll().where { (table.permission eq Permission.ADMIN) and (table.disabled eq false) }.count()
    }

    suspend fun listUsers(begin: Long, count: Int): Slice<UserRecord> = query {
        selectAll().orderBy(table.id to SortOrder.ASC).asSlice(begin, count).map(::deserialize)
    }

    suspend fun listActiveGlobalAdmins(): List<UserRecord> = query {
        selectAll()
            .where { (table.permission eq Permission.ADMIN) and (table.disabled eq false) }
            .orderBy(table.id to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun searchProjectAdminCandidates(
        rawQuery: String,
        excludeUserIds: Set<UserId>,
        limit: Int = 20,
    ): List<UserRecord> = query {
        val needle = rawQuery.trim().lowercase()
        val pattern = if (needle.isNotEmpty()) "%${needle.replace("%", "\\%").replace("_", "\\_")}%" else null
        selectAll()
            .where {
                var cond: Op<Boolean> = (table.disabled eq false) and (table.permission neq Permission.ADMIN)
                if (excludeUserIds.isNotEmpty()) {
                    cond = cond and (table.id notInList excludeUserIds)
                }
                if (pattern != null) {
                    cond = cond and ((table.username.lowerCase() like pattern) or (table.displayName.lowerCase() like pattern))
                }
                cond
            }
            .orderBy(table.username to SortOrder.ASC)
            .limit(limit.coerceIn(1, 50))
            .map(::deserialize)
    }
}
