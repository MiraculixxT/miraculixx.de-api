package de.miraculixx.api.module.stats.vm

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Time based instead of write invalidated: reports arrive constantly, so a write invalidation would never hit.
 * One computation streams every install row once, concurrent callers wait for it.
 */
object VMStatsCache {
    private const val TTL_MILLIS = 60 * 60 * 1000L
    private val mutex = Mutex()
    @Volatile private var cached: VMStatsResponse? = null
    @Volatile private var computedAt = 0L

    fun invalidate() {
        computedAt = 0L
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

    private fun fresh() = cached?.takeIf { System.currentTimeMillis() - computedAt < TTL_MILLIS }
}
