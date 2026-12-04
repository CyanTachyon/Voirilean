package dev.voirilyn.voirilean.database

import dev.voirilyn.voirilean.dataClass.WorkerNodeId
import dev.voirilyn.voirilean.dataClass.WorkerRuntimeEntryView
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.kotlin.datetime.CurrentTimestamp
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

class WorkerRuntimes : SqlDao<WorkerRuntimes.WorkerRuntimeTable>(WorkerRuntimeTable) {
    object WorkerRuntimeTable : Table("worker_runtimes") {
        val workerNodeId = workerNodeId("worker_node_id").references(WorkerNodes.WorkerNodeTable.id)
        val runtimeLockSha256 = char("runtime_lock_sha256", 64)
        val leanToolchain = varchar("lean_toolchain", 128).default("")
        val state = varchar("state", 24).default("READY")
        val errorMessage = text("error_message").nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        override val primaryKey = PrimaryKey(workerNodeId, runtimeLockSha256)
    }

    suspend fun syncReport(
        nodeId: WorkerNodeId,
        readyLocks: List<String>,
        preparingLocks: List<String>,
        failedLocks: Map<String, String>,
        lockVersions: Map<String, String>,
    ) = query {
        val now = Clock.System.now()
        val desired = linkedMapOf<String, Pair<String, String?>>()
        readyLocks.forEach { desired[it] = "READY" to null }
        preparingLocks.forEach { desired[it] = "PREPARING" to null }
        failedLocks.forEach { (k, err) -> desired[k] = "FAILED" to err }

        deleteWhere {
            table.workerNodeId eq nodeId
        }
        for ((lockSha, st) in desired) {
            if (lockSha.length != 64) continue
            insert {
                it[table.workerNodeId] = nodeId
                it[table.runtimeLockSha256] = lockSha
                it[table.leanToolchain] = lockVersions[lockSha].orEmpty().take(128)
                it[table.state] = st.first
                it[table.errorMessage] = st.second
                it[table.updatedAt] = now
            }
        }
    }

    suspend fun upsertState(
        nodeId: WorkerNodeId,
        lockSha: String,
        leanToolchain: String,
        state: String,
        errorMessage: String? = null,
    ) = query {
        if (lockSha.length != 64) return@query
        val now = Clock.System.now()
        val updated = update({ (table.workerNodeId eq nodeId) and (table.runtimeLockSha256 eq lockSha) }) {
            it[table.leanToolchain] = leanToolchain.take(128)
            it[table.state] = state
            it[table.errorMessage] = errorMessage
            it[table.updatedAt] = now
        }
        if (updated == 0) {
            insert {
                it[table.workerNodeId] = nodeId
                it[table.runtimeLockSha256] = lockSha
                it[table.leanToolchain] = leanToolchain.take(128)
                it[table.state] = state
                it[table.errorMessage] = errorMessage
                it[table.updatedAt] = now
            }
        }
    }

    suspend fun listByNode(nodeId: WorkerNodeId): List<WorkerRuntimeEntryView> = query {
        selectAll().where { table.workerNodeId eq nodeId }.map {
            WorkerRuntimeEntryView(
                runtimeLockSha256 = it[table.runtimeLockSha256],
                leanToolchain = it[table.leanToolchain],
                state = it[table.state],
                errorMessage = it[table.errorMessage],
                updatedAt = it[table.updatedAt],
            )
        }
    }
}
