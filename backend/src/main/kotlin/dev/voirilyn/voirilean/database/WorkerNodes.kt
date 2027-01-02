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
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class WorkerNodes : SqlDao<WorkerNodes.WorkerNodeTable>(WorkerNodeTable) {
    object WorkerNodeTable : IdTable<WorkerNodeId>("worker_nodes") {
        override val id = workerNodeId("id").entityId()
        val ownerUserId = userId("owner_user_id").references(Users.UserTable.id).nullable()
        val nodeName = varchar("node_name", 64)
        val label = varchar("label", 128)
        val isBuiltinCentral = bool("is_builtin_central").default(false)
        val enabled = bool("enabled").default(false)
        val configuredSlots = integer("configured_slots").default(1)
        val trusted = bool("trusted").default(false)
        val allowDiagnostic = bool("allow_diagnostic").default(true)
        val allowTypecheck = bool("allow_typecheck").default(false)
        val allowAcceptance = bool("allow_acceptance").default(false)
        val preferRemoteForDiagnostic = bool("prefer_remote_for_diagnostic").default(true)
        val allowAgentSandbox = bool("allow_agent_sandbox").default(false)
        val agentSandboxSlots = integer("agent_sandbox_slots").default(2)
        val agentSandboxMemoryMb = integer("agent_sandbox_memory_mb").default(1536)
        val agentSandboxCpuCores = double("agent_sandbox_cpu_cores").default(1.5)
        val agentSandboxPidsLimit = integer("agent_sandbox_pids_limit").default(256)
        val capacityJson = jsonb("capacity_json", dataJson, WorkerCapacityConfig.serializer()).default(WorkerCapacityConfig())
        val readyEnvs = jsonb("ready_envs", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val failedEnvs = jsonb("failed_envs", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val envVersions = jsonb("env_versions", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val remoteAddress = varchar("remote_address", 64).nullable()
        val osPlatform = varchar("os_platform", 64).nullable()
        val cpuCores = integer("cpu_cores").nullable()
        val memoryTotalBytes = long("memory_total_bytes").nullable()
        val diskTotalBytes = long("disk_total_bytes").nullable()
        val deletedAt = timestamp("deleted_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_worker_owner_name", ownerUserId, nodeName) {
                deletedAt.isNull()
            }
            uniqueIndex("ux_worker_builtin_central", isBuiltinCentral) {
                isBuiltinCentral eq true
            }
        }
    }

    private fun deserialize(row: ResultRow) = WorkerNodeRecord(
        id = row[WorkerNodeTable.id].value,
        ownerUserId = row[WorkerNodeTable.ownerUserId],
        nodeName = row[WorkerNodeTable.nodeName],
        label = row[WorkerNodeTable.label],
        isBuiltinCentral = row[WorkerNodeTable.isBuiltinCentral],
        enabled = row[WorkerNodeTable.enabled],
        configuredSlots = row[WorkerNodeTable.configuredSlots],
        trusted = row[WorkerNodeTable.trusted],
        allowDiagnostic = row[WorkerNodeTable.allowDiagnostic],
        allowTypecheck = row[WorkerNodeTable.allowTypecheck],
        allowAcceptance = row[WorkerNodeTable.allowAcceptance],
        preferRemoteForDiagnostic = row[WorkerNodeTable.preferRemoteForDiagnostic],
        allowAgentSandbox = row[WorkerNodeTable.allowAgentSandbox],
        agentSandboxSlots = row[WorkerNodeTable.agentSandboxSlots],
        agentSandboxMemoryMb = row[WorkerNodeTable.agentSandboxMemoryMb],
        agentSandboxCpuCores = row[WorkerNodeTable.agentSandboxCpuCores],
        agentSandboxPidsLimit = row[WorkerNodeTable.agentSandboxPidsLimit],
        capacity = row[WorkerNodeTable.capacityJson],
        readyEnvs = row[WorkerNodeTable.readyEnvs],
        failedEnvs = row[WorkerNodeTable.failedEnvs],
        envVersions = row[WorkerNodeTable.envVersions],
        remoteAddress = row[WorkerNodeTable.remoteAddress],
        osPlatform = row[WorkerNodeTable.osPlatform],
        cpuCores = row[WorkerNodeTable.cpuCores],
        memoryTotalBytes = row[WorkerNodeTable.memoryTotalBytes],
        diskTotalBytes = row[WorkerNodeTable.diskTotalBytes],
        deletedAt = row[WorkerNodeTable.deletedAt],
    )

    private data class NodeRuntimeFields(
        val configuredSlots: Int,
        val readyEnvs: List<String>,
        val failedEnvs: Map<String, String>,
        val envVersions: Map<String, String>,
        val remoteAddress: String?,
        val osPlatform: String?,
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
    )

    private fun org.jetbrains.exposed.sql.statements.UpdateBuilder<*>.writeRuntimeFields(f: NodeRuntimeFields) {
        this[WorkerNodeTable.configuredSlots] = f.configuredSlots
        this[WorkerNodeTable.readyEnvs] = f.readyEnvs
        this[WorkerNodeTable.failedEnvs] = f.failedEnvs
        this[WorkerNodeTable.envVersions] = f.envVersions
        this[WorkerNodeTable.remoteAddress] = f.remoteAddress
        this[WorkerNodeTable.osPlatform] = f.osPlatform
        this[WorkerNodeTable.cpuCores] = f.cpuCores
        this[WorkerNodeTable.memoryTotalBytes] = f.memoryTotalBytes
        this[WorkerNodeTable.diskTotalBytes] = f.diskTotalBytes
    }

    private suspend fun upsertNode(
        lookup: SqlExpressionBuilder.() -> Op<Boolean>,
        ownerUserId: UserId?,
        nodeName: String,
        label: String,
        isBuiltinCentral: Boolean,
        enabled: Boolean,
        trusted: Boolean,
        allowDiagnostic: Boolean,
        allowTypecheck: Boolean,
        allowAcceptance: Boolean,
        preferRemoteForDiagnostic: Boolean,
        fields: NodeRuntimeFields,
    ): WorkerNodeRecord = query {
        fun updateExisting(row: ResultRow): WorkerNodeRecord {
            val current = deserialize(row)
            val clamped = fields.copy(configuredSlots = current.configuredSlots.coerceAtLeast(1))
            update({ WorkerNodeTable.id eq current.id }) { it.writeRuntimeFields(clamped) }
            return current.copy(
                configuredSlots = clamped.configuredSlots,
                readyEnvs = clamped.readyEnvs,
                failedEnvs = clamped.failedEnvs,
                envVersions = clamped.envVersions,
                remoteAddress = clamped.remoteAddress,
                osPlatform = clamped.osPlatform,
                cpuCores = clamped.cpuCores,
                memoryTotalBytes = clamped.memoryTotalBytes,
                diskTotalBytes = clamped.diskTotalBytes,
            )
        }

        val existing = selectAll().where(lookup).singleOrNull()
        if (existing != null) return@query updateExisting(existing)

        val newId = WorkerNodeId.random()
        val trimmedLabel = label.take(128)
        val inserted = insertIgnore {
            it[table.id] = newId
            it[table.ownerUserId] = ownerUserId
            it[table.nodeName] = nodeName
            it[table.label] = trimmedLabel
            it[table.isBuiltinCentral] = isBuiltinCentral
            it[table.enabled] = enabled
            it[table.trusted] = trusted
            it[table.allowDiagnostic] = allowDiagnostic
            it[table.allowTypecheck] = allowTypecheck
            it[table.allowAcceptance] = allowAcceptance
            it[table.preferRemoteForDiagnostic] = preferRemoteForDiagnostic
            it.writeRuntimeFields(fields)
        }.insertedCount > 0
        if (inserted) {
            WorkerNodeRecord(
                id = newId,
                ownerUserId = ownerUserId,
                nodeName = nodeName,
                label = trimmedLabel,
                isBuiltinCentral = isBuiltinCentral,
                enabled = enabled,
                configuredSlots = fields.configuredSlots,
                trusted = trusted,
                allowDiagnostic = allowDiagnostic,
                allowTypecheck = allowTypecheck,
                allowAcceptance = allowAcceptance,
                preferRemoteForDiagnostic = preferRemoteForDiagnostic,
                readyEnvs = fields.readyEnvs,
                failedEnvs = fields.failedEnvs,
                envVersions = fields.envVersions,
                remoteAddress = fields.remoteAddress,
                osPlatform = fields.osPlatform,
                cpuCores = fields.cpuCores,
                memoryTotalBytes = fields.memoryTotalBytes,
                diskTotalBytes = fields.diskTotalBytes,
            )
        } else {
            updateExisting(selectAll().where(lookup).single())
        }
    }

    suspend fun upsertOnHello(
        ownerUserId: UserId,
        nodeName: String,
        hello: WorkerFrame.WorkerHello,
        remoteAddress: String?,
    ): WorkerNodeRecord = upsertNode(
        lookup = {
            (WorkerNodeTable.ownerUserId eq ownerUserId) and
                (WorkerNodeTable.nodeName eq nodeName) and
                WorkerNodeTable.deletedAt.isNull()
        },
        ownerUserId = ownerUserId,
        nodeName = nodeName,
        label = nodeName,
        isBuiltinCentral = false,
        enabled = false,
        trusted = false,
        allowDiagnostic = true,
        allowTypecheck = false,
        allowAcceptance = false,
        preferRemoteForDiagnostic = true,
        fields = NodeRuntimeFields(
            configuredSlots = hello.hardware.recommendedSlots.coerceAtLeast(1),
            readyEnvs = hello.runtime.readyEnvs.distinct().take(256),
            failedEnvs = hello.runtime.failedEnvs.entries.take(256).associate { it.key to it.value.take(512) },
            envVersions = hello.runtime.envVersions.entries.take(256).associate { it.key to it.value.take(128) },
            remoteAddress = remoteAddress?.take(64),
            osPlatform = hello.hardware.osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            cpuCores = hello.hardware.cpuCores,
            memoryTotalBytes = hello.hardware.memoryTotalBytes,
            diskTotalBytes = hello.hardware.diskTotalBytes,
        ),
    )

    suspend fun upsertBuiltinCentral(
        label: String,
        defaultEnabled: Boolean,
        defaultAllowDiagnostic: Boolean,
        defaultAllowTypecheck: Boolean,
        defaultAllowAcceptance: Boolean,
        defaultPreferRemoteForDiagnostic: Boolean,
        configuredDefaultSlots: Int,
        osPlatform: String? = null,
        cpuCores: Int,
        memoryTotalBytes: Long,
        diskTotalBytes: Long,
        readyEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ): WorkerNodeRecord = upsertNode(
        lookup = { WorkerNodeTable.isBuiltinCentral eq true },
        ownerUserId = null,
        nodeName = "central",
        label = label,
        isBuiltinCentral = true,
        enabled = defaultEnabled,
        trusted = true,
        allowDiagnostic = defaultAllowDiagnostic,
        allowTypecheck = defaultAllowTypecheck,
        allowAcceptance = defaultAllowAcceptance,
        preferRemoteForDiagnostic = defaultPreferRemoteForDiagnostic,
        fields = NodeRuntimeFields(
            configuredSlots = configuredDefaultSlots.coerceAtLeast(1),
            readyEnvs = readyEnvs,
            failedEnvs = failedEnvs,
            envVersions = envVersions,
            remoteAddress = "127.0.0.1",
            osPlatform = osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            cpuCores = cpuCores,
            memoryTotalBytes = memoryTotalBytes,
            diskTotalBytes = diskTotalBytes,
        ),
    )

    suspend fun findById(id: WorkerNodeId, includeDeleted: Boolean = false): WorkerNodeRecord? = query {
        selectAll().where {
            val base = table.id eq id
            if (includeDeleted) base else base and table.deletedAt.isNull()
        }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByOwnerAndName(ownerUserId: UserId, nodeName: String): WorkerNodeRecord? = query {
        selectAll()
            .where { (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) and table.deletedAt.isNull() }
            .singleOrNull()
            ?.let(::deserialize)
    }

    suspend fun findByIds(ids: Collection<WorkerNodeId>): Map<WorkerNodeId, WorkerNodeRecord> {
        val uniq = ids.distinct()
        if (uniq.isEmpty()) return emptyMap()
        return query {
            selectAll().where { table.id inList uniq }.map(::deserialize).associateBy { it.id }
        }
    }

    suspend fun listAll(includeDeleted: Boolean = false): List<WorkerNodeRecord> = query {
        val q = if (includeDeleted) selectAll() else selectAll().where { table.deletedAt.isNull() }
        q.orderBy(table.isBuiltinCentral to SortOrder.DESC, table.nodeName to SortOrder.ASC).map(::deserialize)
    }

    suspend fun listByOwner(ownerUserId: UserId): List<WorkerNodeRecord> = query {
        selectAll().where { (table.ownerUserId eq ownerUserId) and table.deletedAt.isNull() }
            .orderBy(table.nodeName to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countByOwner(ownerUserId: UserId): Int = query {
        selectAll().where { (table.ownerUserId eq ownerUserId) and table.deletedAt.isNull() }.count().toInt()
    }

    suspend fun updateRuntimeReport(
        id: WorkerNodeId,
        readyEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ) = query {
        update({ table.id eq id }) {
            it[table.readyEnvs] = readyEnvs.distinct().take(256)
            it[table.failedEnvs] = failedEnvs.entries.take(256).associate { e -> e.key to e.value.take(512) }
            it[table.envVersions] = envVersions.entries.take(256).associate { e -> e.key to e.value.take(128) }
        }
    }

    suspend fun updateConfig(id: WorkerNodeId, req: UpdateWorkerConfigRequest): WorkerNodeRecord? = query {
        val hasChange = listOf(
            req.label, req.configuredSlots, req.trusted, req.allowDiagnostic, req.allowTypecheck, req.allowAcceptance, req.preferRemoteForDiagnostic, req.enabled,
            req.allowAgentSandbox, req.agentSandboxSlots, req.agentSandboxMemoryMb, req.agentSandboxCpuCores, req.agentSandboxPidsLimit,
            req.capacity,
        ).any { it != null }
        if (hasChange) {
            update({ table.id eq id }) {
                req.label?.let { v -> it[table.label] = v }
                req.configuredSlots?.let { v -> it[table.configuredSlots] = v }
                req.trusted?.let { v -> it[table.trusted] = v }
                req.allowDiagnostic?.let { v -> it[table.allowDiagnostic] = v }
                req.allowTypecheck?.let { v -> it[table.allowTypecheck] = v }
                req.allowAcceptance?.let { v -> it[table.allowAcceptance] = v }
                req.preferRemoteForDiagnostic?.let { v -> it[table.preferRemoteForDiagnostic] = v }
                req.enabled?.let { v -> it[table.enabled] = v }
                req.allowAgentSandbox?.let { v -> it[table.allowAgentSandbox] = v }
                req.agentSandboxSlots?.let { v -> it[table.agentSandboxSlots] = v }
                req.agentSandboxMemoryMb?.let { v -> it[table.agentSandboxMemoryMb] = v }
                req.agentSandboxCpuCores?.let { v -> it[table.agentSandboxCpuCores] = v }
                req.agentSandboxPidsLimit?.let { v -> it[table.agentSandboxPidsLimit] = v }
                req.capacity?.let { v -> it[table.capacityJson] = v }
            }
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun deleteById(id: WorkerNodeId): Boolean = query {
        update({ (table.id eq id) and table.deletedAt.isNull() }) {
            it[table.deletedAt] = Clock.System.now()
            it[table.enabled] = false
        } > 0
    }
}
