package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.module.stats.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * Buffers reports in memory and writes them in batches, so millions of daily reports cost a few transactions per minute.
 * Keyed by install id: a repeated report inside one window only overwrites the pending one.
 * A failed batch is dropped, the install reports again on its next cycle.
 */
object VMIngest {
    private const val MAX_PENDING = 50_000
    private const val BATCH_SIZE = 5_000
    private val servers = ConcurrentHashMap<Long, VMServerRow>()
    private val clients = ConcurrentHashMap<Long, VMClientRow>()
    private val started = AtomicBoolean(false)

    fun offer(row: VMServerRow) {
        if (servers.size < MAX_PENDING || servers.containsKey(row.id)) servers[row.id] = row
    }

    fun offer(row: VMClientRow) {
        if (clients.size < MAX_PENDING || clients.containsKey(row.id)) clients[row.id] = row
    }

    fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(15.seconds)
                flush()
            }
        }
    }

    private suspend fun flush() {
        val serverRows = drain(servers)
        val clientRows = drain(clients)
        if (serverRows.isEmpty() && clientRows.isEmpty()) return
        try {
            val dropped = serverRows.chunked(BATCH_SIZE).sumOf { if (SQLVeinminer.saveServers(it)) 0 else it.size } +
                clientRows.chunked(BATCH_SIZE).sumOf { if (SQLVeinminer.saveClients(it)) 0 else it.size }
            if (dropped > 0) Updater.logger.warn("VM metrics flush dropped {} reports", dropped)
        } catch (exception: Throwable) { // A failed SQLVeinminer init (missing credentials) is an Error, not an Exception
            Updater.logger.error("VM metrics flush failed, dropped {} reports", serverRows.size + clientRows.size, exception)
        }
    }

    private fun <T> drain(map: ConcurrentHashMap<Long, T>): List<T> = map.keys.mapNotNull { map.remove(it) }
}
