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
import org.koin.core.component.inject
import org.koin.dsl.bind
import org.koin.dsl.module
import org.postgresql.Driver
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor

private class ActiveTxElement(val transaction: Transaction) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveTxElement>
}

abstract class SqlDao<T : Table>(table: T) : KoinComponent {
    protected suspend inline fun <R> query(crossinline block: suspend T.() -> R): R {
        if (SqlDatabase.currentActiveTx() != null) {
            return table.block()
        }
        return newSuspendedTransaction(Dispatchers.IO, database) {
            table.block()
        }
    }

    protected suspend inline fun <R> transactionQuery(crossinline block: suspend Transaction.() -> R): R {
        table
        val active = SqlDatabase.currentActiveTx()
        if (active != null) {
            return active.block()
        }
        return newSuspendedTransaction(Dispatchers.IO, database) {
            block()
        }
    }

    protected val database: Database by inject()

    protected open fun onTableInitialized(tx: Transaction) {}

    val table: T by lazy {
        transaction(database) {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(table)
            onTableInitialized(this)
        }
        table
    }
}

object SqlDatabase : KoinComponent {
    private val logger = VoirileanLogger.getLogger()
    private val drivers: List<Driver> = listOf(Driver())

    @Volatile
    private var dataSource: HikariDataSource? = null

    @Volatile
    private var cachedDb: Database? = null

    @PublishedApi
    internal suspend fun currentActiveTx(): Transaction? =
        coroutineContext[ActiveTxElement]?.transaction

    /**
     * Runs [block] inside a single PostgreSQL transaction shared across all DAO calls.
     * Reuses an enclosing active transaction scoped in the current [CoroutineContext].
     */
    suspend fun <R> tx(block: suspend Transaction.() -> R): R {
        val active = currentActiveTx()
        if (active != null) {
            return active.block()
        }
        val db = cachedDb ?: getKoin().get<Database>().also { cachedDb = it }
        return newSuspendedTransaction(Dispatchers.IO, db) {
            withContext(ActiveTxElement(this)) {
                block()
            }
        }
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
            withContext(ActiveTxElement(this)) {
                block()
            }
        }
    }

    fun close() {
        runCatching { dataSource?.close() }
        dataSource = null
        cachedDb = null
    }

    val databases: List<KClass<out SqlDao<*>>> = listOf(
        Users::class,
        Projects::class,
        ProjectAdmins::class,
        Cards::class,
        CardFeedbacks::class,
        WorkerNodes::class,
        Sessions::class,
        CardSplits::class,
        SessionFiles::class,
        Jobs::class,
        ProjectManifests::class,
        ProjectRevisionSnapshots::class,
        ProjectDependencies::class,
        ProjectDependencyRequests::class,
    )

    private fun createHikariDataSource(
        url: String,
        driver: String,
        user: String?,
        password: String?,
        poolSize: Int,
    ) = HikariDataSource(HikariConfig().apply {
        this.driverClassName = driver
        this.jdbcUrl = url
        if (!user.isNullOrEmpty()) this.username = user
        if (!password.isNullOrEmpty()) this.password = password
        this.maximumPoolSize = poolSize.coerceIn(2, 64)
        this.isAutoCommit = false
        this.transactionIsolation = "TRANSACTION_READ_COMMITTED"
        this.poolName = "VoirileanPool"
        validate()
    })

    fun Application.init() {
        initFromConfig(getKoin())
    }

    fun initStandalone(koin: Koin) {
        initFromConfig(koin)
    }

    private fun initFromConfig(koin: Koin) {
        val sqlCfg = ConfigLoader.central.database.sql
        if (sqlCfg.url.isBlank()) {
            logger.severe("Database configuration database.sql.url is blank.")
            shutdown(1, "Database configuration not found.")
        }
        val driver = resolveDriver(sqlCfg.url, sqlCfg.driver)
        initWithParams(
            url = sqlCfg.url,
            driver = driver,
            user = sqlCfg.user,
            password = sqlCfg.password,
            poolSize = sqlCfg.poolSize,
            koin = koin,
        )
    }

    private fun resolveDriver(url: String, driver0: String?): String {
        if (!driver0.isNullOrBlank()) return driver0
        return drivers.find { it.acceptsURL(url) }?.javaClass?.name
            ?: error("No JDBC driver accepts URL: $url")
    }

    private fun initWithParams(
        url: String,
        driver: String,
        user: String?,
        password: String?,
        poolSize: Int,
        koin: Koin,
    ) {
        logger.info("Connecting PostgreSQL: url=$url, poolSize=$poolSize")
        val ds = createHikariDataSource(url, driver, user, password, poolSize)
        val db = Database.connect(ds)
        dataSource = ds
        cachedDb = db
        val module = module(createdAtStart = true) {
            single { db }.bind<Database>()
            databases.forEach { dao ->
                @Suppress("UNCHECKED_CAST")
                single { dao.primaryConstructor!!.call() }.bind(dao as KClass<SqlDao<*>>)
            }
        }
        koin.loadModules(listOf(module))

        // Always create missing tables/columns eagerly at startup (outside any read-only or user tx).
        databases.forEach { dao ->
            koin.get<SqlDao<*>>(dao).table
        }
    }
}

abstract class WrapColumnType<Base : Any, T : Any>(
    private val base: ColumnType<Base>,
    private val warp: (Base) -> T,
    private val unwrap: (T) -> Base,
) : ColumnType<T>() {
    override fun sqlType() = base.sqlType()
    override fun valueFromDB(value: Any) = base.valueFromDB(value)?.let(warp)
    override fun notNullValueToDB(value: T): Any = base.notNullValueToDB(unwrap(value))
}

class UserIdColumnType : WrapColumnType<Int, UserId>(IntegerColumnType(), ::UserId, UserId::value)
fun Table.userId(name: String) = registerColumn(name, UserIdColumnType())

class ProjectIdColumnType : WrapColumnType<String, ProjectId>(VarCharColumnType(64), ::ProjectId, ProjectId::value)
fun Table.projectId(name: String) = registerColumn(name, ProjectIdColumnType())

class CardIdColumnType : WrapColumnType<String, CardId>(VarCharColumnType(128), ::CardId, CardId::value)
fun Table.cardId(name: String) = registerColumn(name, CardIdColumnType())

class SplitIdColumnType : WrapColumnType<UUID, SplitId>(UUIDColumnType(), { SplitId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.splitId(name: String) = registerColumn(name, SplitIdColumnType())

class SessionIdColumnType : WrapColumnType<UUID, SessionId>(UUIDColumnType(), { SessionId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.sessionId(name: String) = registerColumn(name, SessionIdColumnType())

class JobIdColumnType : WrapColumnType<UUID, JobId>(UUIDColumnType(), { JobId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.jobId(name: String) = registerColumn(name, JobIdColumnType())

class WorkerNodeIdColumnType : WrapColumnType<UUID, WorkerNodeId>(UUIDColumnType(), { WorkerNodeId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.workerNodeId(name: String) = registerColumn(name, WorkerNodeIdColumnType())

class DependencyRequestIdColumnType : WrapColumnType<UUID, DependencyRequestId>(UUIDColumnType(), { DependencyRequestId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.dependencyRequestId(name: String) = registerColumn(name, DependencyRequestIdColumnType())
