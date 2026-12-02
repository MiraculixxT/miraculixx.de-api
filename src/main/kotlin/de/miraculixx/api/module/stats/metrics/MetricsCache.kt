package de.miraculixx.api.module.stats.metrics

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Time based instead of write invalidated: reports arrive constantly, so a write invalidation would never hit.
 * One stats computation streams every install row once, concurrent callers wait for it.
 * The history only changes with the daily snapshot, [invalidate] runs right after it.
 */
class MetricsCache<S : Any, H : Any>(private val computeStats: suspend () -> S, private val computeHistory: suspend (Int) -> H) {
    private val mutex = Mutex()
    @Volatile private var cached: S? = null
    @Volatile private var computedAt = 0L
    private val history = ConcurrentHashMap<Int, Pair<Long, H>>()

    fun invalidate() {
        computedAt = 0L
        history.clear()
    }

    suspend fun get(): S {
        fresh()?.let { return it }
        return mutex.withLock {
            fresh() ?: computeStats().also {
                cached = it
                computedAt = System.currentTimeMillis()
            }
        }
    }

    suspend fun history(days: Int): H {
        history[days]?.takeIf { System.currentTimeMillis() - it.first < TTL_MILLIS }?.let { return it.second }
        return computeHistory(days).also { history[days] = System.currentTimeMillis() to it }
    }

    private fun fresh() = cached?.takeIf { System.currentTimeMillis() - computedAt < TTL_MILLIS }

    private companion object {
        const val TTL_MILLIS = 60 * 60 * 1000L
    }
}
