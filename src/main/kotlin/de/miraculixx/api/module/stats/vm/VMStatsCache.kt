package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.module.stats.metrics.MetricsCache

// Lambdas instead of references, a bound reference would open the database connection on first access
val VMStatsCache = MetricsCache({ SQLVeinminer.fetchStats() }, { SQLVeinminer.fetchMcHistory(it) })
