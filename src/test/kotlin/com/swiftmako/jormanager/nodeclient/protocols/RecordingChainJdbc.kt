package com.swiftmako.jormanager.nodeclient.protocols

import com.swiftmako.jormanager.entities.ChainBlock
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.ChainRepositoryCustom
import com.swiftmako.jormanager.repositories.ChainRepositoryImpl
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.withSettings
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor

class RecordingChainJdbc {
    val statements: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val commits = AtomicInteger()
    val rollbacks = AtomicInteger()
    private val sequence = AtomicLong(1L)
    private val committedRows = Collections.synchronizedList(mutableListOf<ChainBlock>())

    @Volatile
    var failNextInsert: SQLException? = null

    val dataSource: DataSource =
        proxy(DataSource::class.java) { method, _ ->
            when (method) {
                "getConnection" -> createConnection()
                "unwrap" -> null
                "isWrapperFor" -> false
                else -> error("Unsupported DataSource method: $method")
            }
        }

    val repository: ChainRepository = createTransactionalRepository()

    fun resetCounts() {
        statements.clear()
        commits.set(0)
        rollbacks.set(0)
    }

    fun seed(vararg blocks: ChainBlock) {
        synchronized(committedRows) {
            for (block in blocks) {
                committedRows.add(block.copy(id = block.id ?: sequence.getAndIncrement()))
            }
        }
    }

    fun rows(): List<ChainBlock> =
        synchronized(committedRows) {
            committedRows.sortedBy { it.blockNumber }
        }

    private fun createTransactionalRepository(): ChainRepository {
        val impl = ChainRepositoryImpl(JdbcTemplate(dataSource))
        val txManager = DataSourceTransactionManager(dataSource)
        val interceptor =
            TransactionInterceptor().apply {
                transactionManager = txManager
                transactionAttributeSource = AnnotationTransactionAttributeSource()
            }
        val customProxy =
            ProxyFactory(impl)
                .apply {
                    addInterface(ChainRepositoryCustom::class.java)
                    addAdvice(interceptor)
                }.proxy as ChainRepositoryCustom

        return mock(
            ChainRepository::class.java,
            withSettings().defaultAnswer { invocation ->
                val method = invocation.method
                if (method.declaringClass == ChainRepositoryCustom::class.java) {
                    try {
                        method.invoke(customProxy, *(invocation.arguments ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                } else {
                    error("Unexpected JPA ChainRepository call on hot path: ${method.name}")
                }
            },
        )
    }

    private fun createConnection(): Connection {
        var autoCommit = false
        var closed = false
        var working = synchronized(committedRows) { committedRows.toMutableList() }

        fun flushIfAutoCommit() {
            if (autoCommit) {
                synchronized(committedRows) {
                    committedRows.clear()
                    committedRows.addAll(working)
                }
            }
        }

        return proxy(Connection::class.java) { method, args ->
            when (method) {
                "getAutoCommit" -> autoCommit
                "setAutoCommit" -> {
                    autoCommit = args[0] as Boolean
                    null
                }
                "isReadOnly" -> false
                "setReadOnly" -> null
                "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED
                "setTransactionIsolation" -> null
                "clearWarnings", "close" -> {
                    closed = true
                    null
                }
                "isClosed" -> closed
                "commit" -> {
                    synchronized(committedRows) {
                        committedRows.clear()
                        committedRows.addAll(working)
                    }
                    commits.incrementAndGet()
                    null
                }
                "rollback" -> {
                    working = synchronized(committedRows) { committedRows.toMutableList() }
                    rollbacks.incrementAndGet()
                    null
                }
                "prepareStatement" -> createPreparedStatement(args[0] as String, working, ::flushIfAutoCommit)
                "createStatement" -> createPlainStatement(working, ::flushIfAutoCommit)
                "unwrap" -> null
                "isWrapperFor" -> false
                else -> error("Unsupported Connection method: $method")
            }
        }
    }

    private fun createPlainStatement(
        working: MutableList<ChainBlock>,
        onMutate: () -> Unit,
    ): java.sql.Statement =
        proxy(java.sql.Statement::class.java) { method, args ->
            when (method) {
                "executeUpdate" -> {
                    val sql = args[0] as String
                    statements.add(sql)
                    val updated = executeUpdate(sql, emptyMap(), working)
                    onMutate()
                    updated
                }
                "getWarnings" -> null
                "clearWarnings", "close" -> null
                "isClosed" -> false
                "unwrap" -> null
                "isWrapperFor" -> false
                else -> error("Unsupported Statement method: $method")
            }
        }

    private fun createPreparedStatement(
        sql: String,
        working: MutableList<ChainBlock>,
        onMutate: () -> Unit,
    ): PreparedStatement {
        val params = HashMap<Int, Any?>()
        return proxy(PreparedStatement::class.java) { method, args ->
            when (method) {
                "setLong" -> {
                    params[args[0] as Int] = (args[1] as Number).toLong()
                    null
                }
                "setString" -> {
                    params[args[0] as Int] = args[1] as String?
                    null
                }
                "setObject" -> {
                    params[args[0] as Int] = args[1]
                    null
                }
                "executeQuery" -> {
                    statements.add(sql)
                    executeQuery(sql, params, working)
                }
                "executeUpdate" -> {
                    statements.add(sql)
                    val updated = executeUpdate(sql, params, working)
                    onMutate()
                    updated
                }
                "getWarnings" -> null
                "clearWarnings", "close" -> null
                "isClosed" -> false
                "unwrap" -> null
                "isWrapperFor" -> false
                else -> error("Unsupported PreparedStatement method: $method ($sql)")
            }
        }
    }

    private fun executeQuery(
        sql: String,
        params: Map<Int, Any?>,
        working: List<ChainBlock>,
    ): ResultSet =
        when (sql) {
            "SELECT eta_v FROM chain WHERE block_number = ? LIMIT 1" -> {
                val target = (params[1] as Number).toLong()
                val match =
                    working
                        .sortedByDescending { it.blockNumber }
                        .firstOrNull { it.blockNumber == target }
                createResultSet(if (match == null) emptyList() else listOf(arrayOf<Any?>(match.etaV)))
            }
            "SELECT block_number, hash FROM chain WHERE slot_number = ? LIMIT 1" -> {
                val target = (params[1] as Number).toLong()
                val match =
                    working
                        .sortedByDescending { it.slotNumber }
                        .firstOrNull { it.slotNumber == target }
                createResultSet(if (match == null) emptyList() else listOf(arrayOf<Any?>(match.blockNumber, match.hash)))
            }
            "SELECT block_number, slot_number, hash, prev_hash FROM chain WHERE block_number BETWEEN ? AND ? OR block_number = (SELECT MAX(block_number) FROM chain)" -> {
                val minBlock = (params[1] as Number).toLong()
                val maxBlock = (params[2] as Number).toLong()
                val maxExistingBlock = working.maxOfOrNull { it.blockNumber }
                val matches =
                    working
                        .filter { it.blockNumber in minBlock..maxBlock || (maxExistingBlock != null && it.blockNumber == maxExistingBlock) }
                        .sortedBy { it.blockNumber }
                        .map { arrayOf<Any?>(it.blockNumber, it.slotNumber, it.hash, it.prevHash) }
                createResultSet(matches)
            }
            else -> error("Unexpected SELECT SQL: $sql")
        }

    private fun executeUpdate(
        sql: String,
        params: Map<Int, Any?>,
        working: MutableList<ChainBlock>,
    ): Int =
        when {
            sql == "DELETE FROM chain" -> {
                val removed = working.size
                working.clear()
                removed
            }
            sql == "DELETE FROM chain WHERE block_number >= ?" -> {
                val minBlock = (params[1] as Number).toLong()
                val before = working.size
                working.removeIf { it.blockNumber >= minBlock }
                before - working.size
            }
            sql.startsWith("INSERT INTO chain (id, block_number, slot_number, hash, prev_hash, eta_v, pool_id, leader_vrf) VALUES ") -> {
                failNextInsert?.let { failure ->
                    failNextInsert = null
                    throw failure
                }
                val tuplePattern = "(nextval('hibernate_sequence'), ?, ?, ?, ?, ?, ?, ?)"
                val valuesClause = sql.removePrefix("INSERT INTO chain (id, block_number, slot_number, hash, prev_hash, eta_v, pool_id, leader_vrf) VALUES ")
                val tuples = valuesClause.split(", (nextval").size
                val expectedSql = (0 until tuples).joinToString(", ") { tuplePattern }
                check(valuesClause == expectedSql) { "Malformed multi-row INSERT VALUES clause: $sql" }
                var paramIndex = 1
                repeat(tuples) {
                    working.add(
                        ChainBlock(
                            id = sequence.getAndIncrement(),
                            blockNumber = (params[paramIndex++] as Number).toLong(),
                            slotNumber = (params[paramIndex++] as Number).toLong(),
                            hash = params[paramIndex++] as String,
                            prevHash = params[paramIndex++] as String,
                            etaV = params[paramIndex++] as String,
                            poolId = params[paramIndex++] as String,
                            leaderVrf = params[paramIndex++] as String,
                        ),
                    )
                }
                tuples
            }
            else -> error("Unexpected DML SQL: $sql")
        }

    private fun createResultSet(rows: List<Array<Any?>>): ResultSet {
        var index = -1
        return proxy(ResultSet::class.java) { method, args ->
            when (method) {
                "next" -> {
                    index++
                    index < rows.size
                }
                "getString" -> rows[index][(args[0] as Int) - 1] as String?
                "getLong" -> (rows[index][(args[0] as Int) - 1] as Number).toLong()
                "wasNull" -> rows[index][0] == null
                "close" -> null
                "isClosed" -> false
                else -> error("Unsupported ResultSet method: $method")
            }
        }
    }

    private fun <T> proxy(
        iface: Class<T>,
        handler: (String, Array<Any?>) -> Any?,
    ): T =
        iface.cast(
            Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
                when (method.name) {
                    "toString" -> "${iface.simpleName}Proxy"
                    "hashCode" -> System.identityHashCode(this)
                    "equals" -> false
                    else -> handler(method.name, args ?: emptyArray())
                }
            },
        )
}
