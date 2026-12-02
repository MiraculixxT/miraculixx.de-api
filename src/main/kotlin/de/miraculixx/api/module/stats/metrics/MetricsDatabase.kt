package de.miraculixx.api.module.stats.metrics

import de.miraculixx.api.data.databaseCredentials
import de.miraculixx.api.module.stats.DatabaseStructure
import de.miraculixx.api.module.stats.Updater
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import kotlin.math.round

/**
 * Shared base of every project's metrics tables, all in one database (credentials block `metrics`) and told apart by [prefix].
 * Each project gets its own connection and [lock], statements on one connection must never interleave transactions.
 * Strings are interned in `<prefix>_dict` (type, value), [dictTypes] is the number of types the project uses.
 */
abstract class MetricsDatabase(protected val prefix: String, dictTypes: Int) : DatabaseStructure(Updater.logger, databaseCredentials.metrics) {
    protected companion object {
        const val IN_CHUNK = 500
        const val DELETE_CHUNK = 10_000
    }

    protected val lock = Mutex()
    private val dictCache = List(dictTypes) { HashMap<String, Int>() }

    /** Runs inside [lock] right before a transaction starts */
    protected open fun beforeTransaction() {}

    /** Ids resolved inside a rolled back transaction or removed by a cleanup no longer exist */
    protected open fun clearCaches() = dictCache.forEach { it.clear() }

    @OptIn(InternalAPI::class)
    protected suspend fun transaction(name: String, size: Int, block: suspend () -> Unit): Boolean = lock.withLock {
        beforeTransaction()
        buildStatement("START TRANSACTION").use { it.execute() }
        try {
            block()
            buildStatement("COMMIT").use { it.execute() }
            true
        } catch (exception: Exception) {
            runCatching { buildStatement("ROLLBACK").use { it.execute() } }
            clearCaches()
            logger.error("{} save of {} {} failed", prefix.uppercase(), size, name, exception)
            false
        }
    }

    /** Same as [transaction] for callers that already hold [lock], returns the block result or null after a rollback */
    @OptIn(InternalAPI::class)
    protected suspend fun <T> lockedTransaction(name: String, block: suspend () -> T): T? {
        buildStatement("START TRANSACTION").use { it.execute() }
        return try {
            block().also { buildStatement("COMMIT").use { it.execute() } }
        } catch (exception: Exception) {
            runCatching { buildStatement("ROLLBACK").use { it.execute() } }
            logger.error("{} {} failed", prefix.uppercase(), name, exception)
            null
        }
    }

    @OptIn(InternalAPI::class)
    protected suspend fun resolveDict(type: Int, values: Collection<String>): Map<String, Int> {
        val cache = dictCache[type]
        val missing = values.filterTo(HashSet()) { it !in cache }
        if (missing.isEmpty()) return cache
        selectDict(type, missing)
        val absent = missing.filter { it !in cache }
        if (absent.isNotEmpty()) {
            buildStatement("INSERT IGNORE INTO ${prefix}_dict (type, value) VALUES (?, ?)").use { statement ->
                absent.forEach {
                    statement.setInt(1, type)
                    statement.setString(2, it)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            selectDict(type, absent)
        }
        return cache
    }

    @OptIn(InternalAPI::class)
    private suspend fun selectDict(type: Int, values: Collection<String>) = values.chunked(IN_CHUNK).forEach { chunk ->
        buildStatement("SELECT id, value FROM ${prefix}_dict WHERE type = ? AND value IN (${chunk.joinToString(",") { "?" }})").use { statement ->
            statement.setInt(1, type)
            chunk.forEachIndexed { index, value -> statement.setString(index + 2, value) }
            statement.executeQuery().use { rs -> while (rs.next()) dictCache[type][rs.getString(2)] = rs.getInt(1) }
        }
    }

    /** Every dict id to its value, for aggregations that stream id columns */
    protected suspend fun dictNames(): Map<Int, String> {
        val names = HashMap<Int, String>()
        query("SELECT id, value FROM ${prefix}_dict") { names[it.getInt(1)] = it.getString(2) }
        return names
    }

    @OptIn(InternalAPI::class)
    protected suspend fun query(sql: String, row: (ResultSet) -> Unit) = buildStatement(sql).use { statement ->
        statement.fetchSize = 10_000
        statement.executeQuery().use { rs -> while (rs.next()) row(rs) }
    }

    @OptIn(InternalAPI::class)
    protected suspend fun update(sql: String): Int = buildStatement(sql).use { it.executeUpdate() }

    protected suspend fun deleteChunked(sql: String): Int {
        var total = 0
        while (true) {
            val removed = update(sql)
            total += removed
            if (removed < DELETE_CHUNK) return total
        }
    }

    protected fun PreparedStatement.setNullableInt(index: Int, value: Int?) =
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)

    protected fun <K> HashMap<K, Int>.increment(key: K, by: Int = 1) {
        merge(key, by, Int::plus)
    }

    protected fun Map<Int, Int>.named(name: (Int) -> String): Map<String, Int> {
        val named = HashMap<String, Int>()
        forEach { (key, count) -> named.merge(name(key), count, Int::plus) }
        return named.sortedByCount()
    }

    protected fun Map<String, Int>.sortedByCount() = entries.sortedByDescending { it.value }.associate { it.key to it.value }

    protected class RangeAccumulator {
        private var min = Int.MAX_VALUE
        private var max = 0
        private var sum = 0L
        private var count = 0

        fun add(value: Int) {
            if (value < min) min = value
            if (value > max) max = value
            sum += value
            count++
        }

        fun result() = if (count == 0) MetricsRange(0, 0, 0.0) else MetricsRange(min, max, round(sum * 100.0 / count) / 100)
    }
}
