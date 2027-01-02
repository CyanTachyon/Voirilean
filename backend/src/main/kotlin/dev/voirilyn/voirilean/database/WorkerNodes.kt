package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.utils.FileUtils
import kotlinx.datetime.Clock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.json.jsonb
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import java.security.SecureRandom

class WorkerNodes : SqlDao<WorkerNodes.WorkerNodeTable>(WorkerNodeTable) {
    companion object {
        private val secureRandom = SecureRandom()

        fun generateAuthToken(): String =
            "vlw_" + FileUtils.toHex(ByteArray(24).also(secureRandom::nextBytes))
    }

    object WorkerNodeTable : IdTable<WorkerNodeId>("worker_nodes") {
        override val id = workerNodeId("id").entityId()
        val ownerUserId = userId("owner_user_id").references(Users.UserTable.id).nullable()
        val nodeName = varchar("node_name", 64)
        val authToken = varchar("auth_token", 64).nullable()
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
            uniqueIndex("ux_worker_auth_token", authToken) {
                authToken.isNotNull() and deletedAt.isNull()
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
        authToken = row[WorkerNodeTable.authToken],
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

    private fun WorkerFrame.WorkerHello.toRuntimeFields(remoteAddress: String?) = NodeRuntimeFields(
        configuredSlots = hardware.recommendedSlots.coerceAtLeast(1),
        readyEnvs = runtime.readyEnvs.distinct().take(256),
        failedEnvs = runtime.failedEnvs.entries.take(256).associate { it.key to it.value.take(512) },
        envVersions = runtime.envVersions.entries.take(256).associate { it.key to it.value.take(128) },
        remoteAddress = remoteAddress?.take(64),
        osPlatform = hardware.osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
        cpuCores = hardware.cpuCores,
        memoryTotalBytes = hardware.memoryTotalBytes,
        diskTotalBytes = hardware.diskTotalBytes,
    )

    private fun applyRuntimeUpdate(current: WorkerNodeRecord, fields: NodeRuntimeFields): WorkerNodeRecord {
        val effectiveSlots = if (current.cpuCores == null) {
            maxOf(current.configuredSlots, fields.configuredSlots).coerceAtLeast(1)
        } else {
            current.configuredSlots.coerceAtLeast(1)
        }
        val clamped = fields.copy(configuredSlots = effectiveSlots)
        WorkerNodeTable.update({ WorkerNodeTable.id eq current.id }) { it.writeRuntimeFields(clamped) }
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

    suspend fun updateOnHelloById(
        id: WorkerNodeId,
        hello: WorkerFrame.WorkerHello,
        remoteAddress: String?,
    ): WorkerNodeRecord? = query {
        val row = selectAll()
            .where { (table.id eq id) and table.deletedAt.isNull() and (table.isBuiltinCentral eq false) }
            .singleOrNull() ?: return@query null
        applyRuntimeUpdate(deserialize(row), hello.toRuntimeFields(remoteAddress))
    }

    suspend fun findOrCreateForBundle(ownerUserId: UserId, nodeName: String): WorkerNodeRecord = query {
        val lookup: SqlExpressionBuilder.() -> Op<Boolean> = {
            (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) and table.deletedAt.isNull()
        }
        selectAll().where(lookup).singleOrNull()?.let { return@query deserialize(it) }
        val newId = WorkerNodeId.random()
        val newToken = generateAuthToken()
        val inserted = insertIgnore {
            it[table.id] = newId
            it[table.ownerUserId] = ownerUserId
            it[table.nodeName] = nodeName
            it[table.authToken] = newToken
            it[table.isBuiltinCentral] = false
            it[table.enabled] = false
            it[table.configuredSlots] = 1
            it[table.trusted] = false
            it[table.allowDiagnostic] = true
            it[table.allowTypecheck] = false
            it[table.allowAcceptance] = false
            it[table.preferRemoteForDiagnostic] = true
        }.insertedCount > 0
        if (inserted) {
            WorkerNodeRecord(
                id = newId,
                ownerUserId = ownerUserId,
                nodeName = nodeName,
                authToken = newToken,
                isBuiltinCentral = false,
                enabled = false,
                configuredSlots = 1,
                trusted = false,
                allowDiagnostic = true,
                allowTypecheck = false,
                allowAcceptance = false,
                preferRemoteForDiagnostic = true,
                readyEnvs = emptyList(),
                failedEnvs = emptyMap(),
                envVersions = emptyMap(),
                remoteAddress = null,
                cpuCores = null,
                memoryTotalBytes = null,
                diskTotalBytes = null,
            )
        } else {
            deserialize(selectAll().where(lookup).single())
        }
    }

    suspend fun upsertBuiltinCentral(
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
    ): WorkerNodeRecord = query {
        val fields = NodeRuntimeFields(
            configuredSlots = configuredDefaultSlots.coerceAtLeast(1),
            readyEnvs = readyEnvs,
            failedEnvs = failedEnvs,
            envVersions = envVersions,
            remoteAddress = "127.0.0.1",
            osPlatform = osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            cpuCores = cpuCores,
            memoryTotalBytes = memoryTotalBytes,
            diskTotalBytes = diskTotalBytes,
        )
        val lookup: SqlExpressionBuilder.() -> Op<Boolean> = { WorkerNodeTable.isBuiltinCentral eq true }
        selectAll().where(lookup).singleOrNull()?.let { return@query applyRuntimeUpdate(deserialize(it), fields) }

        val newId = WorkerNodeId.random()
        val inserted = insertIgnore {
            it[table.id] = newId
            it[table.ownerUserId] = null
            it[table.nodeName] = "central"
            it[table.authToken] = null
            it[table.isBuiltinCentral] = true
            it[table.enabled] = defaultEnabled
            it[table.trusted] = true
            it[table.allowDiagnostic] = defaultAllowDiagnostic
            it[table.allowTypecheck] = defaultAllowTypecheck
            it[table.allowAcceptance] = defaultAllowAcceptance
            it[table.preferRemoteForDiagnostic] = defaultPreferRemoteForDiagnostic
            it.writeRuntimeFields(fields)
        }.insertedCount > 0
        if (inserted) {
            WorkerNodeRecord(
                id = newId,
                ownerUserId = null,
                nodeName = "central",
                authToken = null,
                isBuiltinCentral = true,
                enabled = defaultEnabled,
                configuredSlots = fields.configuredSlots,
                trusted = true,
                allowDiagnostic = defaultAllowDiagnostic,
                allowTypecheck = defaultAllowTypecheck,
                allowAcceptance = defaultAllowAcceptance,
                preferRemoteForDiagnostic = defaultPreferRemoteForDiagnostic,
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
            applyRuntimeUpdate(deserialize(selectAll().where(lookup).single()), fields)
        }
    }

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

    suspend fun findByAuthToken(token: String): WorkerNodeRecord? = query {
        selectAll()
            .where { (table.authToken eq token) and table.deletedAt.isNull() and (table.isBuiltinCentral eq false) }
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
            req.nodeName, req.configuredSlots, req.trusted, req.allowDiagnostic, req.allowTypecheck, req.allowAcceptance, req.preferRemoteForDiagnostic, req.enabled,
            req.allowAgentSandbox, req.agentSandboxSlots, req.agentSandboxMemoryMb, req.agentSandboxCpuCores, req.agentSandboxPidsLimit,
            req.capacity,
        ).any { it != null }
        if (hasChange) {
            update({ table.id eq id }) {
                req.nodeName?.let { v -> it[table.nodeName] = v }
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
