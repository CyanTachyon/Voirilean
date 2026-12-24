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
        val enabled = bool("enabled").default(true)
        val configuredSlots = integer("configured_slots").default(1)
        val hardwareMaxSlots = integer("hardware_max_slots").default(1)
        val allowDiagnostic = bool("allow_diagnostic").default(true)
        val allowAcceptance = bool("allow_acceptance").default(false)
        val preferRemoteForDiagnostic = bool("prefer_remote_for_diagnostic").default(true)
        val readyEnvs = jsonb("ready_envs", dataJson, ListSerializer(String.serializer())).default(emptyList())
        val failedEnvs = jsonb("failed_envs", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val envVersions = jsonb("env_versions", dataJson, MapSerializer(String.serializer(), String.serializer())).default(emptyMap())
        val hostname = varchar("hostname", 128).nullable()
        val remoteAddress = varchar("remote_address", 64).nullable()
        val osPlatform = varchar("os_platform", 64).nullable()
        val cpuCores = integer("cpu_cores").nullable()
        val memoryTotalBytes = long("memory_total_bytes").nullable()
        val diskTotalBytes = long("disk_total_bytes").nullable()
        val lastSeenAt = timestamp("last_seen_at").nullable()
        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("ux_worker_owner_name", ownerUserId, nodeName)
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
        hardwareMaxSlots = row[WorkerNodeTable.hardwareMaxSlots],
        allowDiagnostic = row[WorkerNodeTable.allowDiagnostic],
        allowAcceptance = row[WorkerNodeTable.allowAcceptance],
        preferRemoteForDiagnostic = row[WorkerNodeTable.preferRemoteForDiagnostic],
        readyEnvs = row[WorkerNodeTable.readyEnvs],
        failedEnvs = row[WorkerNodeTable.failedEnvs],
        envVersions = row[WorkerNodeTable.envVersions],
        hostname = row[WorkerNodeTable.hostname],
        remoteAddress = row[WorkerNodeTable.remoteAddress],
        osPlatform = row[WorkerNodeTable.osPlatform],
        cpuCores = row[WorkerNodeTable.cpuCores],
        memoryTotalBytes = row[WorkerNodeTable.memoryTotalBytes],
        diskTotalBytes = row[WorkerNodeTable.diskTotalBytes],
        lastSeenAt = row[WorkerNodeTable.lastSeenAt],
    )

    private data class NodeRuntimeFields(
        val hardwareMaxSlots: Int,
        val configuredSlots: Int,
        val readyEnvs: List<String>,
        val failedEnvs: Map<String, String>,
        val envVersions: Map<String, String>,
        val hostname: String,
        val remoteAddress: String?,
        val osPlatform: String?,
        val cpuCores: Int,
        val memoryTotalBytes: Long,
        val diskTotalBytes: Long,
        val lastSeenAt: kotlinx.datetime.Instant,
    )

    private fun org.jetbrains.exposed.sql.statements.UpdateBuilder<*>.writeRuntimeFields(f: NodeRuntimeFields) {
        this[WorkerNodeTable.hardwareMaxSlots] = f.hardwareMaxSlots
        this[WorkerNodeTable.configuredSlots] = f.configuredSlots
        this[WorkerNodeTable.readyEnvs] = f.readyEnvs
        this[WorkerNodeTable.failedEnvs] = f.failedEnvs
        this[WorkerNodeTable.envVersions] = f.envVersions
        this[WorkerNodeTable.hostname] = f.hostname
        this[WorkerNodeTable.remoteAddress] = f.remoteAddress
        this[WorkerNodeTable.osPlatform] = f.osPlatform
        this[WorkerNodeTable.cpuCores] = f.cpuCores
        this[WorkerNodeTable.memoryTotalBytes] = f.memoryTotalBytes
        this[WorkerNodeTable.diskTotalBytes] = f.diskTotalBytes
        this[WorkerNodeTable.lastSeenAt] = f.lastSeenAt
    }

    private fun WorkerNodeRecord.withRuntimeFields(f: NodeRuntimeFields): WorkerNodeRecord = copy(
        hardwareMaxSlots = f.hardwareMaxSlots,
        configuredSlots = f.configuredSlots,
        readyEnvs = f.readyEnvs,
        failedEnvs = f.failedEnvs,
        envVersions = f.envVersions,
        hostname = f.hostname,
        remoteAddress = f.remoteAddress,
        osPlatform = f.osPlatform,
        cpuCores = f.cpuCores,
        memoryTotalBytes = f.memoryTotalBytes,
        diskTotalBytes = f.diskTotalBytes,
        lastSeenAt = f.lastSeenAt,
    )

    private fun WorkerNodeTable.updateExistingRuntime(
        existing: ResultRow,
        fields: NodeRuntimeFields,
    ): WorkerNodeRecord {
        val current = deserialize(existing)
        val clamped = fields.copy(configuredSlots = current.configuredSlots.coerceIn(1, fields.hardwareMaxSlots))
        update({ WorkerNodeTable.id eq current.id }) {
            it.writeRuntimeFields(clamped)
        }
        return current.withRuntimeFields(clamped)
    }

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
        val fields = NodeRuntimeFields(
            hardwareMaxSlots = hwMax,
            configuredSlots = recSlots,
            readyEnvs = hello.readyEnvs.distinct().take(256),
            failedEnvs = hello.failedEnvs.entries.take(256).associate { it.key to it.value.take(512) },
            envVersions = hello.envVersions.entries.take(256).associate { it.key to it.value.take(128) },
            hostname = hello.hostname.take(128),
            remoteAddress = remoteAddress?.take(64),
            osPlatform = hello.hardware.osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            cpuCores = hello.hardware.cpuCores,
            memoryTotalBytes = hello.hardware.memoryTotalBytes,
            diskTotalBytes = hello.hardware.diskTotalBytes,
            lastSeenAt = now,
        )
        if (existing == null) {
            val newId = WorkerNodeId.random()
            val inserted = insertIgnore {
                it[table.id] = newId
                it[table.ownerUserId] = ownerUserId
                it[table.nodeName] = nodeName
                it[table.label] = nodeName
                it[table.enabled] = true
                it[table.allowDiagnostic] = true
                it[table.allowAcceptance] = false
                it.writeRuntimeFields(fields)
            }.insertedCount > 0
            if (inserted) {
                return@query WorkerNodeRecord(
                    id = newId,
                    ownerUserId = ownerUserId,
                    nodeName = nodeName,
                    label = nodeName,
                    isBuiltinCentral = false,
                    enabled = true,
                    configuredSlots = fields.configuredSlots,
                    hardwareMaxSlots = fields.hardwareMaxSlots,
                    allowDiagnostic = true,
                    allowAcceptance = false,
                    preferRemoteForDiagnostic = true,
                    readyEnvs = fields.readyEnvs,
                    failedEnvs = fields.failedEnvs,
                    envVersions = fields.envVersions,
                    hostname = fields.hostname,
                    remoteAddress = fields.remoteAddress,
                    osPlatform = fields.osPlatform,
                    cpuCores = fields.cpuCores,
                    memoryTotalBytes = fields.memoryTotalBytes,
                    diskTotalBytes = fields.diskTotalBytes,
                    lastSeenAt = now,
                )
            }
            val raced = selectAll()
                .where { (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) }
                .single()
            updateExistingRuntime(raced, fields)
        } else {
            updateExistingRuntime(existing, fields)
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
        osPlatform: String? = null,
        cpuCores: Int,
        memoryTotalBytes: Long,
        diskTotalBytes: Long,
        readyEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ): WorkerNodeRecord = query {
        val now = Clock.System.now()
        val existing = selectAll().where { table.isBuiltinCentral eq true }.singleOrNull()
        val hwMax = hardwareMaxSlots.coerceAtLeast(1)
        val recSlots = configuredDefaultSlots.coerceIn(1, hwMax)
        val fields = NodeRuntimeFields(
            hardwareMaxSlots = hwMax,
            configuredSlots = recSlots,
            readyEnvs = readyEnvs,
            failedEnvs = failedEnvs,
            envVersions = envVersions,
            hostname = hostname.take(128),
            remoteAddress = "127.0.0.1",
            osPlatform = osPlatform?.trim()?.takeIf { it.isNotEmpty() }?.take(64),
            cpuCores = cpuCores,
            memoryTotalBytes = memoryTotalBytes,
            diskTotalBytes = diskTotalBytes,
            lastSeenAt = now,
        )
        if (existing == null) {
            val newId = WorkerNodeId.random()
            val trimmedLabel = label.take(128)
            insert {
                it[table.id] = newId
                it[table.ownerUserId] = null
                it[table.nodeName] = "central"
                it[table.label] = trimmedLabel
                it[table.isBuiltinCentral] = true
                it[table.enabled] = defaultEnabled
                it[table.allowDiagnostic] = defaultAllowDiagnostic
                it[table.allowAcceptance] = defaultAllowAcceptance
                it[table.preferRemoteForDiagnostic] = defaultPreferRemoteForDiagnostic
                it.writeRuntimeFields(fields)
            }
            WorkerNodeRecord(
                id = newId,
                ownerUserId = null,
                nodeName = "central",
                label = trimmedLabel,
                isBuiltinCentral = true,
                enabled = defaultEnabled,
                configuredSlots = fields.configuredSlots,
                hardwareMaxSlots = fields.hardwareMaxSlots,
                allowDiagnostic = defaultAllowDiagnostic,
                allowAcceptance = defaultAllowAcceptance,
                preferRemoteForDiagnostic = defaultPreferRemoteForDiagnostic,
                readyEnvs = fields.readyEnvs,
                failedEnvs = fields.failedEnvs,
                envVersions = fields.envVersions,
                hostname = fields.hostname,
                remoteAddress = fields.remoteAddress,
                osPlatform = fields.osPlatform,
                cpuCores = fields.cpuCores,
                memoryTotalBytes = fields.memoryTotalBytes,
                diskTotalBytes = fields.diskTotalBytes,
                lastSeenAt = now,
            )
        } else {
            updateExistingRuntime(existing, fields)
        }
    }

    suspend fun findById(id: WorkerNodeId): WorkerNodeRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun findByOwnerAndName(ownerUserId: UserId, nodeName: String): WorkerNodeRecord? = query {
        selectAll()
            .where { (table.ownerUserId eq ownerUserId) and (table.nodeName eq nodeName) }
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

    suspend fun markDisconnected(id: WorkerNodeId, seenAt: kotlinx.datetime.Instant = Clock.System.now()) = query {
        update({ table.id eq id }) {
            it[table.lastSeenAt] = seenAt
        }
    }

    suspend fun listAll(): List<WorkerNodeRecord> = query {
        selectAll().orderBy(table.isBuiltinCentral to SortOrder.DESC, table.nodeName to SortOrder.ASC).map(::deserialize)
    }

    suspend fun listByOwner(ownerUserId: UserId): List<WorkerNodeRecord> = query {
        selectAll().where { table.ownerUserId eq ownerUserId }
            .orderBy(table.nodeName to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countByOwner(ownerUserId: UserId): Int = query {
        selectAll().where { table.ownerUserId eq ownerUserId }.count().toInt()
    }

    suspend fun updateRuntimeReport(
        id: WorkerNodeId,
        readyEnvs: List<String>,
        failedEnvs: Map<String, String>,
        envVersions: Map<String, String>,
    ) = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.readyEnvs] = readyEnvs.distinct().take(256)
            it[table.failedEnvs] = failedEnvs.entries.take(256).associate { e -> e.key to e.value.take(512) }
            it[table.envVersions] = envVersions.entries.take(256).associate { e -> e.key to e.value.take(128) }
            it[table.lastSeenAt] = now
        }
    }

    suspend fun updateSlots(id: WorkerNodeId, slots: Int): WorkerNodeRecord? = query {
        update({ table.id eq id }) {
            it[table.configuredSlots] = slots
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateRoles(
        id: WorkerNodeId,
        allowDiagnostic: Boolean? = null,
        allowAcceptance: Boolean? = null,
        preferRemoteForDiagnostic: Boolean? = null,
        enabled: Boolean? = null,
    ): WorkerNodeRecord? = query {
        val hasChange = allowDiagnostic != null ||
            allowAcceptance != null ||
            preferRemoteForDiagnostic != null ||
            enabled != null
        if (hasChange) {
            update({ table.id eq id }) {
                if (allowDiagnostic != null) it[table.allowDiagnostic] = allowDiagnostic
                if (allowAcceptance != null) it[table.allowAcceptance] = allowAcceptance
                if (preferRemoteForDiagnostic != null) it[table.preferRemoteForDiagnostic] = preferRemoteForDiagnostic
                if (enabled != null) it[table.enabled] = enabled
            }
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun deleteById(id: WorkerNodeId): Boolean = query {
        Jobs.JobTable.update({ Jobs.JobTable.workerNodeId eq id }) { it[Jobs.JobTable.workerNodeId] = null }
        deleteWhere { table.id eq id } > 0
    }
}
