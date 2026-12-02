package de.miraculixx.api.module.stats.vm

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Time based instead of write invalidated: reports arrive constantly, so a write invalidation would never hit.
 * One computation streams every install row once, concurrent callers wait for it.
 * The history only changes with the daily snapshot, [invalidate] runs right after it.
 */
object VMStatsCache {
    private const val TTL_MILLIS = 60 * 60 * 1000L
    private val mutex = Mutex()
    @Volatile private var cached: VMStatsResponse? = null
    @Volatile private var computedAt = 0L
    private val history = ConcurrentHashMap<Int, Pair<Long, VMHistoryResponse>>()

    fun invalidate() {
        computedAt = 0L
        history.clear()
    }

    suspend fun get(): VMStatsResponse {
        fresh()?.let { return it }
        return mutex.withLock {
            fresh() ?: SQLVeinminer.fetchStats().also {
                cached = it
                computedAt = System.currentTimeMillis()
            }
        }
    }

    suspend fun history(days: Int): VMHistoryResponse {
        history[days]?.takeIf { System.currentTimeMillis() - it.first < TTL_MILLIS }?.let { return it.second }
        return SQLVeinminer.fetchMcHistory(days).also { history[days] = System.currentTimeMillis() to it }
    }

    private fun fresh() = cached?.takeIf { System.currentTimeMillis() - computedAt < TTL_MILLIS }
}
