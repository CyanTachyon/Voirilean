package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class Projects : SqlDao<Projects.ProjectTable>(ProjectTable) {
    companion object {
        val DISPLAY_COMPARATOR: Comparator<ProjectRecord> =
            compareBy<ProjectRecord>({ it.status.displayOrder() }, { it.createdAt }, { it.id.value })

        @JvmStatic
        fun compareProjectDisplayKey(
            aStatus: ProjectStatus,
            aCreatedAtIso: String,
            aSlug: String,
            bStatus: ProjectStatus,
            bCreatedAtIso: String,
            bSlug: String,
        ): Int = DISPLAY_COMPARATOR.compare(
            ProjectRecord(
                id = ProjectId(aSlug),
                moduleRoot = "DummyA",
                title = "",
                goal = "",
                status = aStatus,
                leanToolchain = "",
                runtimeEnvHash = "",
                config = ProjectPolicyConfig(),
                headRevisionSeq = 0L,
                headLeanRevisionSeq = 0L,
                stateVersion = 1L,
                createdAt = Instant.parse(aCreatedAtIso),
            ),
            ProjectRecord(
                id = ProjectId(bSlug),
                moduleRoot = "DummyB",
                title = "",
                goal = "",
                status = bStatus,
                leanToolchain = "",
                runtimeEnvHash = "",
                config = ProjectPolicyConfig(),
                headRevisionSeq = 0L,
                headLeanRevisionSeq = 0L,
                stateVersion = 1L,
                createdAt = Instant.parse(bCreatedAtIso),
            ),
        )
    }

    object ProjectTable : IdTable<ProjectId>("projects") {
        override val id = projectId("id").entityId()
        val moduleRoot = varchar("module_root", 64).uniqueIndex("ux_projects_module_root")
        val title = varchar("title", 256)
        val goal = text("goal")
        val status = enumerationByName<ProjectStatus>("status", 24).default(ProjectStatus.ACTIVE)
        val leanToolchain = varchar("lean_toolchain", 128)
        val runtimeEnvHash = char("runtime_env_hash", 64)
        val config = jsonb("config", dataJson, ProjectPolicyConfig.serializer()).default(ProjectPolicyConfig())
        val headRevisionSeq = long("head_revision_seq").default(0L)
        val headLeanRevisionSeq = long("head_lean_revision_seq").default(0L)
        val stateVersion = long("state_version").default(1L)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)
    }

    private fun deserialize(row: ResultRow) = ProjectRecord(
        id = row[ProjectTable.id].value,
        moduleRoot = row[ProjectTable.moduleRoot],
        title = row[ProjectTable.title],
        goal = row[ProjectTable.goal],
        status = row[ProjectTable.status],
        leanToolchain = row[ProjectTable.leanToolchain],
        runtimeEnvHash = row[ProjectTable.runtimeEnvHash],
        config = row[ProjectTable.config],
        headRevisionSeq = row[ProjectTable.headRevisionSeq],
        headLeanRevisionSeq = row[ProjectTable.headLeanRevisionSeq],
        stateVersion = row[ProjectTable.stateVersion],
        createdAt = row[ProjectTable.createdAt],
    )

    suspend fun lockForUpdate(id: ProjectId): ProjectRecord? = query {
        selectAll().where { table.id eq id }.forUpdate().singleOrNull()?.let(::deserialize)
    }

    suspend fun lockGlobalClaim() = transactionQuery {
        exec("SELECT pg_advisory_xact_lock(701234567)")
    }

    suspend fun lockDependencyGraph() = transactionQuery {
        exec("SELECT pg_advisory_xact_lock(701234569)")
    }

    suspend fun create(
        id: ProjectId,
        moduleRoot: String,
        title: String,
        goal: String,
        leanToolchain: String,
        runtimeEnvHash: String,
        config: ProjectPolicyConfig,
    ) = query {
        insert {
            it[table.id] = id
            it[table.moduleRoot] = moduleRoot
            it[table.title] = title
            it[table.goal] = goal
            it[table.status] = ProjectStatus.ACTIVE
            it[table.leanToolchain] = leanToolchain
            it[table.runtimeEnvHash] = runtimeEnvHash
            it[table.config] = config
            it[table.stateVersion] = 1L
            it[table.createdAt] = Clock.System.now()
        }
    }

    suspend fun findById(id: ProjectId): ProjectRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByModuleRoot(moduleRoot: String): ProjectRecord? = query {
        selectAll().where { table.moduleRoot eq moduleRoot }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByIds(ids: Collection<ProjectId>): Map<ProjectId, ProjectRecord> {
        val distinct = ids.distinct()
        if (distinct.isEmpty()) return emptyMap()
        return query {
            selectAll().where { table.id inList distinct }
                .map(::deserialize)
                .associateBy { it.id }
        }
    }

    suspend fun listAll(): List<ProjectRecord> = query {
        selectAll()
            .orderBy(table.createdAt to SortOrder.ASC, table.id to SortOrder.ASC)
            .map(::deserialize)
            .sortedWith(DISPLAY_COMPARATOR)
    }

    suspend fun resolve(requestedProjectId: String?, allowDefaultFallback: Boolean = true): ProjectRecord? {
        if (!requestedProjectId.isNullOrBlank()) {
            val pid = requestedProjectId.trim().toProjectIdOrNull() ?: return null
            return findById(pid)
        }
        return if (allowDefaultFallback) listAll().firstOrNull() else null
    }

    suspend fun bumpStateVersion(id: ProjectId) = query {
        update({ table.id eq id }) {
            it[table.stateVersion] = table.stateVersion + 1L
        }
    }

    suspend fun advanceRevision(
        id: ProjectId,
        leanChanged: Boolean,
    ): Long = query {
        val currentSeq = select(table.headRevisionSeq)
            .where { table.id eq id }
            .single()[table.headRevisionSeq]
        val nextSeq = currentSeq + 1L
        update({ table.id eq id }) {
            it[table.headRevisionSeq] = nextSeq
            if (leanChanged) it[table.headLeanRevisionSeq] = nextSeq
            it[table.stateVersion] = table.stateVersion + 1L
        }
        nextSeq
    }

    suspend fun updateProject(
        id: ProjectId,
        title: String? = null,
        goal: String? = null,
        status: ProjectStatus? = null,
        leanToolchain: String? = null,
        runtimeEnvHash: String? = null,
        config: ProjectPolicyConfig? = null,
    ): Boolean = query {
        update({ table.id eq id }) {
            if (title != null) it[table.title] = title
            if (goal != null) it[table.goal] = goal
            if (status != null) it[table.status] = status
            if (leanToolchain != null) it[table.leanToolchain] = leanToolchain
            if (runtimeEnvHash != null) it[table.runtimeEnvHash] = runtimeEnvHash
            if (config != null) it[table.config] = config
            it[table.stateVersion] = table.stateVersion + 1L
        } > 0
    }
}
