package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.module.stats.metrics.MetricsQueue

object VMIngest {
    // Lambdas, a bound reference would open the database connection outside the flush error handling
    private val servers = MetricsQueue("VM servers") { SQLVeinminer.saveServers(it) }
    private val clients = MetricsQueue("VM clients") { SQLVeinminer.saveClients(it) }

    fun offer(row: VMServerRow) = servers.offer(row.id, row)

    fun offer(row: VMClientRow) = clients.offer(row.id, row)
}
