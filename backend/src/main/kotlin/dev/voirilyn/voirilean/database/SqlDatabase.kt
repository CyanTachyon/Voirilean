package dev.voirilyn.voirilean.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.Power.shutdown
import io.ktor.server.application.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.koin.core.Koin
import org.koin.core.component.KoinComponent
import org.koin.dsl.bind
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

private class ActiveTxElement(
    val transaction: Transaction,
    val afterCommit: MutableList<() -> Unit> = mutableListOf(),
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveTxElement>
}

abstract class SqlDao<T : Table>(val table: T) {
    protected suspend inline fun <R> query(crossinline block: suspend T.() -> R): R =
        SqlDatabase.tx { table.block() }

    protected suspend inline fun <R> transactionQuery(crossinline block: suspend Transaction.() -> R): R =
        SqlDatabase.tx { block() }
}

object SqlDatabase : KoinComponent {
    private val logger = VoirileanLogger.getLogger()

    @Volatile
    private var dataSource: HikariDataSource? = null

    @Volatile
    private var cachedDb: Database? = null

    @PublishedApi
    internal suspend fun currentActiveTx(): Transaction? =
        coroutineContext[ActiveTxElement]?.transaction

    /** Registers a callback to execute immediately after the enclosing PostgreSQL transaction commits. */
    suspend fun onAfterCommit(action: () -> Unit) {
        val elem = coroutineContext[ActiveTxElement]
        if (elem != null) synchronized(elem.afterCommit) { elem.afterCommit.add(action) }
        else action()
    }

    /**
     * Runs [block] inside a single PostgreSQL transaction shared across all DAO calls.
     * Reuses an enclosing active transaction scoped in the current [CoroutineContext].
     */
    suspend fun <R> tx(block: suspend Transaction.() -> R): R {
        currentActiveTx()?.let { return it.block() }
        val db = cachedDb ?: getKoin().get<Database>().also { cachedDb = it }
        var hooks: List<() -> Unit> = emptyList()
        val result = newSuspendedTransaction(Dispatchers.IO, db) {
            val elem = ActiveTxElement(this)
            withContext(elem) { block() }.also {
                hooks = synchronized(elem.afterCommit) { elem.afterCommit.toList() }
            }
        }
        hooks.forEach { runCatching(it) }
        return result
    }

    /**
     * Runs [block] inside a single PostgreSQL `REPEATABLE READ READ ONLY` transaction so multi-table
     * mark-and-sweep reads (e.g. `StorageJanitor`) observe one atomic MVCC snapshot.
     */
    suspend fun <R> txRepeatableReadOnly(block: suspend Transaction.() -> R): R {
        val db = cachedDb ?: getKoin().get<Database>().also { cachedDb = it }
        return newSuspendedTransaction(
            context = Dispatchers.IO,
            db = db,
            transactionIsolation = java.sql.Connection.TRANSACTION_REPEATABLE_READ,
            readOnly = true,
        ) {
            withContext(ActiveTxElement(this)) { block() }
        }
    }

    fun close() {
        runCatching { dataSource?.close() }
        dataSource = null
        cachedDb = null
    }

    fun Application.init() = init(getKoin())

    fun init(koin: Koin) {
        val sqlCfg = ConfigLoader.central.database.sql
        if (sqlCfg.url.isBlank()) {
            logger.severe("Database configuration database.sql.url is blank.")
            shutdown(1, "Database configuration not found.")
        }
        logger.info("Connecting PostgreSQL: url=${sqlCfg.url}, poolSize=${sqlCfg.poolSize}")
        val ds = HikariDataSource(HikariConfig().apply {
            driverClassName = "org.postgresql.Driver"
            jdbcUrl = sqlCfg.url
            if (sqlCfg.user.isNotEmpty()) username = sqlCfg.user
            if (sqlCfg.password.isNotEmpty()) password = sqlCfg.password
            maximumPoolSize = sqlCfg.poolSize.coerceIn(2, 64)
            isAutoCommit = false
            transactionIsolation = "TRANSACTION_READ_COMMITTED"
            poolName = "VoirileanPool"
            validate()
        })
        val db = Database.connect(ds)
        dataSource = ds
        cachedDb = db

        val daos = mutableListOf<SqlDao<*>>()
        koin.loadModules(listOf(module(createdAtStart = true) {
            single { db }.bind<Database>()
            regDao(daos, Users())
            regDao(daos, EmailVerificationCodes())
            regDao(daos, Projects())
            regDao(daos, ProjectAdmins())
            regDao(daos, Cards())
            regDao(daos, CardFeedbacks())
            regDao(daos, WorkerNodes())
            regDao(daos, Sessions())
            regDao(daos, CardSplits())
            regDao(daos, SessionFiles())
            regDao(daos, Jobs())
            regDao(daos, ProjectManifests())
            regDao(daos, ProjectRevisionSnapshots())
            regDao(daos, ProjectDependencies())
            regDao(daos, ProjectDependencyRequests())
            regDao(daos, UserLlmProfiles())
            regDao(daos, AgentRuns())
        }))

        // Create missing tables/columns in a single startup DDL transaction.
        transaction(db) {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(*daos.map { it.table }.toTypedArray())
        }
    }

    private inline fun <reified T : SqlDao<*>> org.koin.core.module.Module.regDao(
        daos: MutableList<SqlDao<*>>,
        dao: T,
    ) {
        daos += dao
        single { dao }
    }
}

enum class AdvisoryLockKey(val id: Long) {
    GLOBAL_CLAIM(701234567L),
    USER_ADMIN_UPDATE(701234568L),
    DEPENDENCY_GRAPH(701234569L),
}

/** Raw SQL required: Exposed DSL has no expression for PostgreSQL transaction-scoped `pg_advisory_xact_lock`. */
fun Transaction.advisoryXactLock(key: AdvisoryLockKey) {
    exec("SELECT pg_advisory_xact_lock(${key.id})")
}

class WrapColumnType<Base : Any, T : Any>(
    private val base: ColumnType<Base>,
    private val wrap: (Base) -> T,
    private val unwrap: (T) -> Base,
) : ColumnType<T>() {
    override fun sqlType() = base.sqlType()
    override fun valueFromDB(value: Any) = base.valueFromDB(value)?.let(wrap)
    override fun notNullValueToDB(value: T): Any = base.notNullValueToDB(unwrap(value))
}

private fun <Base : Any, T : Any> Table.wrapped(
    name: String,
    base: ColumnType<Base>,
    wrap: (Base) -> T,
    unwrap: (T) -> Base,
) = registerColumn(name, WrapColumnType(base, wrap, unwrap))

private fun <T : Any> Table.uuidId(name: String, wrap: (String) -> T, unwrap: (T) -> String) =
    wrapped(name, UUIDColumnType(), { wrap(it.toString()) }, { UUID.fromString(unwrap(it)) })

fun Table.userId(name: String) = wrapped(name, IntegerColumnType(), ::UserId, UserId::value)
fun Table.projectId(name: String) = wrapped(name, VarCharColumnType(64), ::ProjectId, ProjectId::value)
fun Table.cardId(name: String) = wrapped(name, VarCharColumnType(128), ::CardId, CardId::value)
fun Table.splitId(name: String) = uuidId(name, ::SplitId, SplitId::value)
fun Table.sessionId(name: String) = uuidId(name, ::SessionId, SessionId::value)
fun Table.jobId(name: String) = uuidId(name, ::JobId, JobId::value)
fun Table.workerNodeId(name: String) = uuidId(name, ::WorkerNodeId, WorkerNodeId::value)
fun Table.dependencyRequestId(name: String) = uuidId(name, ::DependencyRequestId, DependencyRequestId::value)
