package dev.voirilyn.voirilean.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.utils.Power.shutdown
import io.ktor.server.application.*
import io.ktor.server.config.*
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.koin.core.Koin
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.dsl.bind
import org.koin.dsl.module
import org.postgresql.Driver
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor

abstract class SqlDao<T : Table>(table: T) : KoinComponent {
    protected suspend inline fun <R> query(crossinline block: suspend T.() -> R): R {
        val current = TransactionManager.currentOrNull()
        if (current != null && !current.connection.isClosed) {
            return table.block()
        }
        return newSuspendedTransaction(Dispatchers.IO, database) {
            table.block()
        }
    }

    protected suspend inline fun <R> transactionQuery(crossinline block: suspend Transaction.() -> R): R {
        table
        val current = TransactionManager.currentOrNull()
        if (current != null && !current.connection.isClosed) {
            return current.block()
        }
        return newSuspendedTransaction(Dispatchers.IO, database) {
            block()
        }
    }

    protected val database: Database by inject()
    open fun Transaction.init() = Unit

    val table: T by lazy {
        transaction(database) {
            @Suppress("DEPRECATION")
            SchemaUtils.createMissingTablesAndColumns(table)
            init()
        }
        table
    }
}

object SqlDatabase : KoinComponent {
    private val logger = VoirileanLogger.getLogger()
    private val drivers: List<Driver> = listOf(Driver())

    /**
     * Runs [block] inside a single PostgreSQL transaction shared across all DAO calls.
     * Reuses an enclosing active transaction if already inside one.
     */
    suspend fun <R> tx(block: suspend Transaction.() -> R): R {
        val current = TransactionManager.currentOrNull()
        if (current != null && !current.connection.isClosed) {
            return current.block()
        }
        val db: Database by inject()
        return newSuspendedTransaction(Dispatchers.IO, db) {
            block()
        }
    }

    val databases: List<KClass<out SqlDao<*>>> = listOf(
        Users::class,
        Projects::class,
        Cards::class,
        CardSplits::class,
        CardFeedbacks::class,
        WorkerNodes::class,
        WorkerRuntimes::class,
        Sessions::class,
        SessionFiles::class,
        Diagnostics::class,
        Acceptances::class,
        Revisions::class,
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
        val cfg = environment.config
        val url = cfg.propertyOrNull("database.sql.url")?.getString()
        val driver0 = cfg.propertyOrNull("database.sql.driver")?.getString()
        val user = cfg.propertyOrNull("database.sql.user")?.getString()
        val password = cfg.propertyOrNull("database.sql.password")?.getString()
        val lazyInit = cfg.propertyOrNull("database.sql.lazyInit")?.getString()?.toBoolean() ?: false
        val poolSize = cfg.propertyOrNull("database.sql.poolSize")?.getString()?.toIntOrNull() ?: 10

        if (url == null) {
            logger.severe("Database configuration database.sql.url not found.")
            shutdown(1, "Database configuration not found.")
        }

        val driver = resolveDriver(url, driver0)
        initWithParams(url, driver, user, password, poolSize, lazyInit, getKoin())
    }

    fun initStandalone(yamlText: String, koin: Koin) {
        val node = com.charleskorn.kaml.Yaml.default.parseToYamlNode(yamlText)
        val sql = (node as? com.charleskorn.kaml.YamlMap)
            ?.get<com.charleskorn.kaml.YamlMap>("database")
            ?.get<com.charleskorn.kaml.YamlMap>("sql")
            ?: error("Missing database.sql in config")
        fun str(key: String) = (sql.get<com.charleskorn.kaml.YamlNode>(key) as? com.charleskorn.kaml.YamlScalar)?.content
        val url = str("url") ?: error("Missing database.sql.url")
        val driver0 = str("driver")?.takeIf { it != "null" }
        val user = str("user")
        val password = str("password")
        val poolSize = str("poolSize")?.toIntOrNull() ?: 10
        val driver = resolveDriver(url, driver0)
        initWithParams(url, driver, user, password, poolSize, lazyInit = false, koin = koin)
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
        lazyInit: Boolean,
        koin: Koin,
    ) {
        logger.info("Connecting PostgreSQL: url=$url, poolSize=$poolSize, lazyInit=$lazyInit")
        val ds = createHikariDataSource(url, driver, user, password, poolSize)
        val module = module(!lazyInit) {
            single { Database.connect(ds) }.bind<Database>()
            databases.forEach { dao ->
                @Suppress("UNCHECKED_CAST")
                single { dao.primaryConstructor!!.call() }.bind(dao as KClass<SqlDao<*>>)
            }
        }
        koin.loadModules(listOf(module))

        if (!lazyInit) {
            databases.forEach { dao ->
                koin.get<SqlDao<*>>(dao).table
            }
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

class DiagnosticIdColumnType : WrapColumnType<UUID, DiagnosticId>(UUIDColumnType(), { DiagnosticId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.diagnosticId(name: String) = registerColumn(name, DiagnosticIdColumnType())

class AcceptanceIdColumnType : WrapColumnType<UUID, AcceptanceId>(UUIDColumnType(), { AcceptanceId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.acceptanceId(name: String) = registerColumn(name, AcceptanceIdColumnType())

class WorkerNodeIdColumnType : WrapColumnType<UUID, WorkerNodeId>(UUIDColumnType(), { WorkerNodeId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.workerNodeId(name: String) = registerColumn(name, WorkerNodeIdColumnType())

class RevisionIdColumnType : WrapColumnType<UUID, RevisionId>(UUIDColumnType(), { RevisionId(it.toString()) }, { UUID.fromString(it.value) })
fun Table.revisionId(name: String) = registerColumn(name, RevisionIdColumnType())
