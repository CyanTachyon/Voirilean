package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class WorkerNodes : SqlDao<WorkerNodes.WorkerNodeTable>(WorkerNodeTable) {
    object WorkerNodeTable : IdTable<WorkerNodeId>("worker_nodes") {
        override val id = workerNodeId("id").entityId()
        val ownerUserId = userId("owner_user_id").references(Users.UserTable.id).nullable()
        val nodeName = varchar("node_name", 64)
        val label = varchar("label", 128)
        val isBuiltinCentral = bool("is_builtin_central").default(false)
        val enabled = bool("enabled").default(true)
        val configuredSlots = integer("configured_slots").default(1)
        val hardwareMaxSlots = integer("hardware_max_slots").default(1)
        val allowDiagnostic = bool("allow_diagnostic").default(true)
        val allowAcceptance = bool("allow_acceptance").default(false)
        val preferRemoteForDiagnostic = bool("prefer_remote_for_diagnostic").default(true)
        val readyEnvs = jsonb("ready_envs", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val preparingEnvs = jsonb("preparing_envs", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val failedEnvs = jsonb("failed_envs", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val envVersions = jsonb("env_versions", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val hostname = varchar("hostname", 128).nullable()
        val remoteAddress = varchar("remote_address", 64).nullable()
        val cpuCores = integer("cpu_cores").nullable()
        val memoryTotalBytes = long("memory_total_bytes").nullable()
        val diskTotalBytes = long("disk_total_bytes").nullable()
        val sandboxed = bool("sandboxed").default(false)
        val lastSeenAt = timestamp("last_seen_at").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_worker_owner_name", ownerUserId, nodeName)
        }
    }

    override fun Transaction.init() {
        exec(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS ux_worker_builtin_central
            ON worker_nodes (is_builtin_central)
            WHERE is_builtin_central = true
            """.trimIndent()
        )
    }

    private fun deserialize(row: ResultRow) = WorkerNodeRecord(
        id = row[WorkerNodeTable.id].value,
        ownerUserId = row[WorkerNodeTable.ownerUserId],
        nodeName = row[WorkerNodeTable.nodeName],
        label = row[WorkerNodeTable.label],
        isBuiltinCentral = row[WorkerNodeTable.isBuiltinCentral],
        enabled = row[WorkerNodeTable.enabled],
        configuredSlots = row[WorkerNodeTable.configuredSlots],
        hardwareMaxSlots = row[WorkerNodeTable.hardwareMaxSlots],
        allowDiagnostic = row[WorkerNodeTable.allowDiagnostic],
        allowAcceptance = row[WorkerNodeTable.allowAcceptance],
        preferRemoteForDiagnostic = row[WorkerNodeTable.preferRemoteForDiagnostic],
        readyEnvs = row[WorkerNodeTable.readyEnvs],
        preparingEnvs = row[WorkerNodeTable.preparingEnvs],
        failedEnvs = row[WorkerNodeTable.failedEnvs],
        envVersions = row[WorkerNodeTable.envVersions],
        hostname = row[WorkerNodeTable.hostname],
        remoteAddress = row[WorkerNodeTable.remoteAddress],
        cpuCores = row[WorkerNodeTable.cpuCores],
        memoryTotalBytes = row[WorkerNodeTable.memoryTotalBytes],
        diskTotalBytes = row[WorkerNodeTable.diskTotalBytes],
        sandboxed = row[WorkerNodeTable.sandboxed],
        lastSeenAt = row[WorkerNodeTable.lastSeenAt],
        createdAt = row[WorkerNodeTable.createdAt],
        updatedAt = row[WorkerNodeTable.updatedAt],
    )

    suspend fun upsertOnHello(
        ownerUserId: UserId,
        nodeName: String,
        hello: WorkerFrame.WorkerHello,
        remoteAddress: String?,
    ): WorkerNodeRecord = query {
        val now = Clock.System.now()
        val existing = selectAll()
            .where { (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) }
            .singleOrNull()
        val hwMax = hello.hardware.hardwareMaxSlots.coerceIn(1, 64)
        val recSlots = hello.hardware.recommendedSlots.coerceIn(1, hwMax)
        val cappedReady = hello.readyEnvs.distinct().take(256)
        val cappedPrep = hello.preparingEnvs.distinct().take(256)
        val cappedFailed = hello.failedEnvs.entries.take(256).associate { it.key to it.value.take(512) }
        val cappedVersions = hello.envVersions.entries.take(256).associate { it.key to it.value.take(128) }
        if (existing == null) {
            val newId = WorkerNodeId.random()
            val inserted = insertIgnore {
                it[table.id] = newId
                it[table.ownerUserId] = ownerUserId
                it[table.nodeName] = nodeName
                it[table.label] = nodeName
                it[table.enabled] = true
                it[table.configuredSlots] = recSlots
                it[table.hardwareMaxSlots] = hwMax
                it[table.allowDiagnostic] = true
                it[table.allowAcceptance] = false
                it[table.readyEnvs] = cappedReady
                it[table.preparingEnvs] = cappedPrep
                it[table.failedEnvs] = cappedFailed
                it[table.envVersions] = cappedVersions
                it[table.hostname] = hello.hostname.take(128)
                it[table.remoteAddress] = remoteAddress?.take(64)
                it[table.cpuCores] = hello.hardware.cpuCores
                it[table.memoryTotalBytes] = hello.hardware.memoryTotalBytes
                it[table.diskTotalBytes] = hello.hardware.diskTotalBytes
                it[table.sandboxed] = hello.sandboxed
                it[table.lastSeenAt] = now
                it[table.createdAt] = now
                it[table.updatedAt] = now
            }.insertedCount > 0
            if (inserted) {
                return@query selectAll().where { table.id eq newId }.single().let(::deserialize)
            }
            val raced = selectAll()
                .where { (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) }
                .single()
            val id = raced[table.id].value
            val clampedSlots = raced[table.configuredSlots].coerceIn(1, hwMax)
            update({ table.id eq id }) {
                it[table.hardwareMaxSlots] = hwMax
                it[table.configuredSlots] = clampedSlots
                it[table.readyEnvs] = cappedReady
                it[table.preparingEnvs] = cappedPrep
                it[table.failedEnvs] = cappedFailed
                it[table.envVersions] = cappedVersions
                it[table.hostname] = hello.hostname.take(128)
                it[table.remoteAddress] = remoteAddress?.take(64)
                it[table.cpuCores] = hello.hardware.cpuCores
                it[table.memoryTotalBytes] = hello.hardware.memoryTotalBytes
                it[table.diskTotalBytes] = hello.hardware.diskTotalBytes
                it[table.sandboxed] = hello.sandboxed
                it[table.lastSeenAt] = now
                it[table.updatedAt] = now
            }
            selectAll().where { table.id eq id }.single().let(::deserialize)
        } else {
            val id = existing[table.id].value
            val clampedSlots = existing[table.configuredSlots].coerceIn(1, hwMax)
            update({ table.id eq id }) {
                it[table.hardwareMaxSlots] = hwMax
                it[table.configuredSlots] = clampedSlots
                it[table.readyEnvs] = cappedReady
                it[table.preparingEnvs] = cappedPrep
                it[table.failedEnvs] = cappedFailed
                it[table.envVersions] = cappedVersions
                it[table.hostname] = hello.hostname.take(128)
                it[table.remoteAddress] = remoteAddress?.take(64)
                it[table.cpuCores] = hello.hardware.cpuCores
                it[table.memoryTotalBytes] = hello.hardware.memoryTotalBytes
                it[table.diskTotalBytes] = hello.hardware.diskTotalBytes
                it[table.sandboxed] = hello.sandboxed
                it[table.lastSeenAt] = now
                it[table.updatedAt] = now
            }
            selectAll().where { table.id eq id }.single().let(::deserialize)
        }
    }

    suspend fun upsertBuiltinCentral(
        label: String,
        defaultEnabled: Boolean,
        defaultAllowDiagnostic: Boolean,
        defaultAllowAcceptance: Boolean,
        defaultPreferRemoteForDiagnostic: Boolean,
        configuredDefaultSlots: Int,
        hardwareMaxSlots: Int,
        hostname: String,
        cpuCores: Int,
        memoryTotalBytes: Long,
        diskTotalBytes: Long,
        sandboxed: Boolean,
        readyEnvs: List<String>,
        preparingEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ): WorkerNodeRecord = query {
        val now = Clock.System.now()
        val existing = selectAll().where { table.isBuiltinCentral eq true }.singleOrNull()
        val hwMax = hardwareMaxSlots.coerceAtLeast(1)
        val recSlots = configuredDefaultSlots.coerceIn(1, hwMax)
        if (existing == null) {
            val newId = WorkerNodeId.random()
            insert {
                it[table.id] = newId
                it[table.ownerUserId] = null
                it[table.nodeName] = "central"
                it[table.label] = label.take(128)
                it[table.isBuiltinCentral] = true
                it[table.enabled] = defaultEnabled
                it[table.configuredSlots] = recSlots
                it[table.hardwareMaxSlots] = hwMax
                it[table.allowDiagnostic] = defaultAllowDiagnostic
                it[table.allowAcceptance] = defaultAllowAcceptance
                it[table.preferRemoteForDiagnostic] = defaultPreferRemoteForDiagnostic
                it[table.readyEnvs] = readyEnvs
                it[table.preparingEnvs] = preparingEnvs
                it[table.failedEnvs] = failedEnvs
                it[table.envVersions] = envVersions
                it[table.hostname] = hostname.take(128)
                it[table.remoteAddress] = "127.0.0.1"
                it[table.cpuCores] = cpuCores
                it[table.memoryTotalBytes] = memoryTotalBytes
                it[table.diskTotalBytes] = diskTotalBytes
                it[table.sandboxed] = sandboxed
                it[table.lastSeenAt] = now
                it[table.createdAt] = now
                it[table.updatedAt] = now
            }
            selectAll().where { table.id eq newId }.single().let(::deserialize)
        } else {
            val id = existing[table.id].value
            val clampedSlots = existing[table.configuredSlots].coerceIn(1, hwMax)
            update({ table.id eq id }) {
                it[table.hardwareMaxSlots] = hwMax
                it[table.configuredSlots] = clampedSlots
                it[table.readyEnvs] = readyEnvs
                it[table.preparingEnvs] = preparingEnvs
                it[table.failedEnvs] = failedEnvs
                it[table.envVersions] = envVersions
                it[table.hostname] = hostname.take(128)
                it[table.remoteAddress] = "127.0.0.1"
                it[table.cpuCores] = cpuCores
                it[table.memoryTotalBytes] = memoryTotalBytes
                it[table.diskTotalBytes] = diskTotalBytes
                it[table.sandboxed] = sandboxed
                it[table.lastSeenAt] = now
                it[table.updatedAt] = now
            }
            selectAll().where { table.id eq id }.single().let(::deserialize)
        }
    }

    suspend fun findById(id: WorkerNodeId): WorkerNodeRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listAll(): List<WorkerNodeRecord> = query {
        selectAll().orderBy(table.isBuiltinCentral to SortOrder.DESC, table.createdAt to SortOrder.ASC).map(::deserialize)
    }

    suspend fun listByOwner(ownerUserId: UserId): List<WorkerNodeRecord> = query {
        selectAll().where { table.ownerUserId eq ownerUserId }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countByOwner(ownerUserId: UserId): Int = query {
        selectAll().where { table.ownerUserId eq ownerUserId }.count().toInt()
    }

    suspend fun updateRuntimeReport(
        id: WorkerNodeId,
        readyEnvs: List<String>,
        preparingEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ) = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.readyEnvs] = readyEnvs.distinct().take(256)
            it[table.preparingEnvs] = preparingEnvs.distinct().take(256)
            it[table.failedEnvs] = failedEnvs.entries.take(256).associate { e -> e.key to e.value.take(512) }
            it[table.envVersions] = envVersions.entries.take(256).associate { e -> e.key to e.value.take(128) }
            it[table.lastSeenAt] = now
            it[table.updatedAt] = now
        }
    }

    suspend fun updateSlots(id: WorkerNodeId, slots: Int): WorkerNodeRecord? = query {
        update({ table.id eq id }) {
            it[table.configuredSlots] = slots
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateRoles(
        id: WorkerNodeId,
        allowDiagnostic: Boolean? = null,
        allowAcceptance: Boolean? = null,
        preferRemoteForDiagnostic: Boolean? = null,
        enabled: Boolean? = null,
        label: String? = null,
    ): WorkerNodeRecord? = query {
        update({ table.id eq id }) {
            if (allowDiagnostic != null) it[table.allowDiagnostic] = allowDiagnostic
            if (allowAcceptance != null) it[table.allowAcceptance] = allowAcceptance
            if (preferRemoteForDiagnostic != null) it[table.preferRemoteForDiagnostic] = preferRemoteForDiagnostic
            if (enabled != null) it[table.enabled] = enabled
            if (label != null) it[table.label] = label.take(128)
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun deleteById(id: WorkerNodeId): Boolean = query {
        Jobs.JobTable.update({ Jobs.JobTable.workerNodeId eq id }) { it[Jobs.JobTable.workerNodeId] = null }
        deleteWhere { table.id eq id } > 0
    }
}
