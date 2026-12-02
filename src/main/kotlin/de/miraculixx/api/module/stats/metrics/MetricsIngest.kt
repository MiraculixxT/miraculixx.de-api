package de.miraculixx.api.module.stats.metrics

import de.miraculixx.api.module.stats.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Buffers reports in memory and writes them in batches, so millions of daily reports cost a few transactions per minute.
 * Keyed by install id: a repeated report inside one window only overwrites the pending one.
 * A failed batch is dropped, the install reports again on its next cycle.
 */
class MetricsQueue<T>(private val name: String, private val save: suspend (List<T>) -> Boolean) {
    private val pending = ConcurrentHashMap<Long, T>()

    init {
        MetricsIngest.queues += this
    }

    fun offer(id: Long, row: T) {
        if (pending.size < MAX_PENDING || pending.containsKey(id)) pending[id] = row
    }

    internal suspend fun flush() {
        val rows = pending.keys.mapNotNull { pending.remove(it) }
        if (rows.isEmpty()) return
        try {
            val dropped = rows.chunked(BATCH_SIZE).sumOf { if (save(it)) 0 else it.size }
            if (dropped > 0) Updater.logger.warn("{} metrics flush dropped {} reports", name, dropped)
        } catch (exception: Throwable) { // A failed database init (missing credentials) is an Error, not an Exception
            Updater.logger.error("{} metrics flush failed, dropped {} reports", name, rows.size, exception)
        }
    }

    private companion object {
        const val MAX_PENDING = 50_000
        const val BATCH_SIZE = 5_000
    }
}

/** Flushes every [MetricsQueue] every 15 seconds, queues register themselves on creation */
object MetricsIngest {
    internal val queues = CopyOnWriteArrayList<MetricsQueue<*>>()
    private val started = AtomicBoolean(false)

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(15.seconds)
                queues.forEach { it.flush() }
            }
        }
    }
}
