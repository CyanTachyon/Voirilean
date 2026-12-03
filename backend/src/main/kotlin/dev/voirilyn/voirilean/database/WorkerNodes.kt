package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.utils.single
import dev.voirilyn.voirilean.database.utils.singleOrNull
import kotlinx.datetime.Clock
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class WorkerNodes : SqlDao<WorkerNodes.WorkerNodeTable>(WorkerNodeTable) {
    object WorkerNodeTable : IdTable<WorkerNodeId>("worker_nodes") {
        override val id = workerNodeId("id").entityId()
        val ownerUserId = userId("owner_user_id").references(Users.UserTable.id)
        val nodeName = varchar("node_name", 64)
        val label = varchar("label", 128)
        val enabled = bool("enabled").default(true)
        val configuredSlots = integer("configured_slots").default(1)
        val hardwareMaxSlots = integer("hardware_max_slots").default(1)
        val allowDiagnostic = bool("allow_diagnostic").default(true)
        val allowAcceptance = bool("allow_acceptance").default(false)
        val runtimeLockSha256 = char("runtime_lock_sha256", 64).nullable()
        val leanVersion = varchar("lean_version", 128).nullable()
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

    private fun deserialize(row: ResultRow) = WorkerNodeRecord(
        id = row[WorkerNodeTable.id].value,
        ownerUserId = row[WorkerNodeTable.ownerUserId],
        nodeName = row[WorkerNodeTable.nodeName],
        label = row[WorkerNodeTable.label],
        enabled = row[WorkerNodeTable.enabled],
        configuredSlots = row[WorkerNodeTable.configuredSlots],
        hardwareMaxSlots = row[WorkerNodeTable.hardwareMaxSlots],
        allowDiagnostic = row[WorkerNodeTable.allowDiagnostic],
        allowAcceptance = row[WorkerNodeTable.allowAcceptance],
        runtimeLockSha256 = row[WorkerNodeTable.runtimeLockSha256],
        leanVersion = row[WorkerNodeTable.leanVersion],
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
        val hwMax = hello.hardware.hardwareMaxSlots.coerceAtLeast(1)
        val recSlots = hello.hardware.recommendedSlots.coerceIn(1, hwMax)
        if (existing == null) {
            val newId = WorkerNodeId.random()
            insert {
                it[table.id] = newId
                it[table.ownerUserId] = ownerUserId
                it[table.nodeName] = nodeName
                it[table.label] = nodeName
                it[table.enabled] = true
                it[table.configuredSlots] = recSlots
                it[table.hardwareMaxSlots] = hwMax
                it[table.allowDiagnostic] = true
                it[table.allowAcceptance] = false
                it[table.runtimeLockSha256] = hello.runtimeLockSha256
                it[table.leanVersion] = hello.leanVersion?.take(128)
                it[table.hostname] = hello.hostname.take(128)
                it[table.remoteAddress] = remoteAddress?.take(64)
                it[table.cpuCores] = hello.hardware.cpuCores
                it[table.memoryTotalBytes] = hello.hardware.memoryTotalBytes
                it[table.diskTotalBytes] = hello.hardware.diskTotalBytes
                it[table.sandboxed] = hello.sandboxed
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
                it[table.runtimeLockSha256] = hello.runtimeLockSha256
                it[table.leanVersion] = hello.leanVersion?.take(128)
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

    suspend fun findById(id: WorkerNodeId): WorkerNodeRecord? = query {
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun listAll(): List<WorkerNodeRecord> = query {
        selectAll().orderBy(table.createdAt to SortOrder.ASC).map(::deserialize)
    }

    suspend fun listByOwner(ownerUserId: UserId): List<WorkerNodeRecord> = query {
        selectAll().where { table.ownerUserId eq ownerUserId }
            .orderBy(table.createdAt to SortOrder.ASC)
            .map(::deserialize)
    }

    suspend fun countByOwner(ownerUserId: UserId): Int = query {
        selectAll().where { table.ownerUserId eq ownerUserId }.count().toInt()
    }

    suspend fun touchLastSeen(id: WorkerNodeId) = query {
        val now = Clock.System.now()
        update({ table.id eq id }) {
            it[table.lastSeenAt] = now
        }
    }

    suspend fun updateSlots(id: WorkerNodeId, slots: Int): WorkerNodeRecord? = query {
        update({ table.id eq id }) {
            it[table.configuredSlots] = slots
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun updateRoles(id: WorkerNodeId, req: UpdateWorkerRolesRequest): WorkerNodeRecord? = query {
        update({ table.id eq id }) {
            if (req.allowDiagnostic != null) it[table.allowDiagnostic] = req.allowDiagnostic
            if (req.allowAcceptance != null) it[table.allowAcceptance] = req.allowAcceptance
            if (req.enabled != null) it[table.enabled] = req.enabled
            if (req.label != null) it[table.label] = req.label.take(128)
            it[table.updatedAt] = Clock.System.now()
        }
        selectAll().where { table.id eq id }.singleOrNull()?.let(::deserialize)
    }

    suspend fun deleteById(id: WorkerNodeId): Boolean = query {
        deleteWhere { table.id eq id } > 0
    }
}
