package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Projects : SqlDao<Projects.ProjectTable>(ProjectTable) {
    object ProjectTable : IdTable<ProjectId>("projects") {
        override val id = projectId("id").entityId()
        val slug = varchar("slug", 64).uniqueIndex()
        val title = varchar("title", 256)
        val goal = text("goal")
        val overviewPath = varchar("overview_path", 256).default("OVERVIEW.md")
        val status = enumerationByName<ProjectStatus>("status", 24).default(ProjectStatus.ACTIVE).index()
        val leanToolchain = varchar("lean_toolchain", 128)
        val runtimeLockSha256 = char("runtime_lock_sha256", 64)
        val config = jsonb("config", dataJson, ProjectPolicyConfig.serializer()).default(ProjectPolicyConfig())
        val genesisCardId = cardId("genesis_card_id").nullable()
        val terminalCardId = cardId("terminal_card_id").nullable()
        val headRevisionId = revisionId("head_revision_id").nullable()
        val headRevisionSeq = long("head_revision_seq").default(0L)
        val headLeanRevisionSeq = long("head_lean_revision_seq").default(0L)
        val stateVersion = long("state_version").default(1L)
        val createdByUserId = userId("created_by_user_id").references(Users.UserTable.id).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = ProjectRecord(
        id = row[ProjectTable.id].value,
        slug = row[ProjectTable.slug],
        title = row[ProjectTable.title],
        goal = row[ProjectTable.goal],
        overviewPath = row[ProjectTable.overviewPath],
        status = row[ProjectTable.status],
        leanToolchain = row[ProjectTable.leanToolchain],
        runtimeLockSha256 = row[ProjectTable.runtimeLockSha256],
        config = row[ProjectTable.config],
        genesisCardId = row[ProjectTable.genesisCardId],
        terminalCardId = row[ProjectTable.terminalCardId],
        headRevisionId = row[ProjectTable.headRevisionId],
        headRevisionSeq = row[ProjectTable.headRevisionSeq],
        headLeanRevisionSeq = row[ProjectTable.headLeanRevisionSeq],
        stateVersion = row[ProjectTable.stateVersion],
        createdByUserId = row[ProjectTable.createdByUserId],
        createdAt = row[ProjectTable.createdAt],
        updatedAt = row[ProjectTable.updatedAt],
    )

    suspend fun lockForUpdate(id: ProjectId): ProjectRecord? = query {
        selectAll().where { table.id eq id }.forUpdate().singleOrNull()?.let(::deserialize)
    }

    suspend fun lockGlobalClaim() = transactionQuery {
        exec("SELECT pg_advisory_xact_lock(701234567)")
    }

    suspend fun create(
        id: ProjectId,
        title: String,
        goal: String,
        leanToolchain: String,
        runtimeLockSha256: String,
        config: ProjectPolicyConfig,
        genesisCardId: CardId?,
        createdByUserId: UserId?,
    ): ProjectRecord = query {
        val now = Clock.System.now()
        insert {
            it[table.id] = id
            it[table.slug] = id.value
            it[table.title] = title
            it[table.goal] = goal
            it[table.overviewPath] = "OVERVIEW.md"
            it[table.status] = ProjectStatus.ACTIVE
            it[table.leanToolchain] = leanToolchain
            it[table.runtimeLockSha256] = runtimeLockSha256
            it[table.config] = config
            it[table.genesisCardId] = genesisCardId
            it[table.stateVersion] = 1L
            it[table.createdByUserId] = createdByUserId
            it[table.createdAt] = now
            it[table.updatedAt] = now
        }
        selectAll().where { table.id eq id }.single().let(::deserialize)
    }

    suspend fun findById(id: ProjectId): ProjectRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findBySlugOrNull(slug: String): ProjectRecord? = query {
        selectAll().where { table.slug eq slug }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listAll(): List<ProjectRecord> = query {
        selectAll().orderBy(table.createdAt to SortOrder.ASC).map(::deserialize)
    }

    suspend fun listByRuntimeLock(lockSha: String): List<ProjectRecord> = query {
        selectAll().where { table.runtimeLockSha256 eq lockSha }.map(::deserialize)
    }

    suspend fun bumpStateVersion(id: ProjectId) = query {
        update({ table.id eq id }) {
            it[table.stateVersion] = table.stateVersion + 1L
            it[table.updatedAt] = Clock.System.now()
        }
    }

    suspend fun updateHeadRevision(
        id: ProjectId,
        revId: RevisionId,
        revSeq: Long,
        leanChanged: Boolean,
    ) = query {
        update({ table.id eq id }) {
            it[table.headRevisionId] = revId
            it[table.headRevisionSeq] = revSeq
            if (leanChanged) it[table.headLeanRevisionSeq] = revSeq
            it[table.stateVersion] = table.stateVersion + 1L
            it[table.updatedAt] = Clock.System.now()
        }
    }

    suspend fun updateProject(
        id: ProjectId,
        title: String? = null,
        goal: String? = null,
        status: ProjectStatus? = null,
        leanToolchain: String? = null,
        runtimeLockSha256: String? = null,
        config: ProjectPolicyConfig? = null,
        genesisCardId: CardId? = null,
        terminalCardId: CardId? = null,
        clearTerminalCard: Boolean = false,
    ): ProjectRecord? = query {
        update({ table.id eq id }) {
            if (title != null) it[table.title] = title
            if (goal != null) it[table.goal] = goal
            if (status != null) it[table.status] = status
            if (leanToolchain != null) it[table.leanToolchain] = leanToolchain
            if (runtimeLockSha256 != null) it[table.runtimeLockSha256] = runtimeLockSha256
            if (config != null) it[table.config] = config
            if (genesisCardId != null) it[table.genesisCardId] = genesisCardId
            if (clearTerminalCard) it[table.terminalCardId] = null
            else if (terminalCardId != null) it[table.terminalCardId] = terminalCardId
            it[table.stateVersion] = table.stateVersion + 1L
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun deleteById(id: ProjectId): Boolean = query {
        deleteWhere { table.id eq id } > 0
    }
}
