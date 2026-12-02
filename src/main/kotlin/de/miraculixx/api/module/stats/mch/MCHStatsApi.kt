package de.miraculixx.api.module.stats.mch

import de.miraculixx.api.module.stats.metrics.MetricsApi
import de.miraculixx.api.module.stats.metrics.MetricsCache
import de.miraculixx.api.module.stats.metrics.MetricsHistorySeries
import de.miraculixx.api.module.stats.metrics.MetricsQueue
import de.miraculixx.api.module.stats.metrics.MetricsRange
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

/** Usage since the install's previous report */
@Serializable
data class MCHChallengeReport(val active: Boolean = false, val starts: Int = 0, val minutes: Int = 0)

@Serializable
data class MCHServerReport(
    val id: String,
    val platform: String,
    val mcVersion: String,
    val version: String,
    val keyConnected: Boolean,
    val addons: Int = 0,
    val challenges: Map<String, MCHChallengeReport> = emptyMap(),
)

data class MCHUsageDelta(val starts: Int, val minutes: Int)

data class MCHServerRow(
    val id: Long,
    val platform: String,
    val mcVersion: String,
    val version: String,
    val keyed: Boolean,
    val addons: Int,
    val active: List<String>,
    /** Only challenges with any start or play time */
    val usage: Map<String, MCHUsageDelta>,
)

/** [active] counts installs right now, the other fields sum up the last [MCHStatsResponse.usageDays] days of reports */
@Serializable
data class MCHUsage(val active: Int, val played: Int, val starts: Long, val minutes: Long)

/** Every report ever received, keyed and free combined, never expires. [since] is the first day with usage */
@Serializable
data class MCHTotal(val played: Long, val starts: Long, val minutes: Long, val since: String)

@Serializable
data class MCHChallengeStats(val key: String, val keyed: MCHUsage, val free: MCHUsage, val allTime: MCHTotal? = null)

@Serializable
data class MCHServerStats(
    val total: Int,
    /** Servers with a connected MUtils account */
    val keyed: Int,
    val platforms: Map<String, Int>,
    val mcVersions: Map<String, Int>,
    val versions: Map<String, Int>,
    val addons: MetricsRange,
    val withAddons: Int,
)

@Serializable
data class MCHStatsResponse(
    val generatedAt: String,
    val usageDays: Int,
    val servers: MCHServerStats,
    /** Sorted by active installs descending */
    val challenges: List<MCHChallengeStats>,
)

@Serializable
data class MCHChallengeSeries(val key: String, val active: List<Int>, val played: List<Int>, val starts: List<Long>, val minutes: List<Long>)

@Serializable
data class MCHHistoryResponse(
    val generatedAt: String,
    val days: List<String>,
    /** Aligned to days, sorted by installs on the latest day */
    val versions: List<MetricsHistorySeries>,
    /** Aligned to days, keyed and free combined, sorted by active installs on the latest day */
    val challenges: List<MCHChallengeSeries>,
)

// Lambdas instead of references, a bound reference would open the database connection outside the error handling
private val queue = MetricsQueue<MCHServerRow>("MCH servers") { SQLChallenge.saveServers(it) }
val MCHStatsCache = MetricsCache({ SQLChallenge.fetchStats() }, { SQLChallenge.fetchHistory(it) })

object MCHStatsApi {
    private const val MAX_CHALLENGES = 128
    private const val MAX_STARTS = 100_000
    private const val MAX_MINUTES = 1_000_000
    private const val MAX_ADDONS = 1_000
    private val platformRegex = Regex("^[a-z0-9_-]{1,32}$")
    private val challengeRegex = Regex("^[A-Z0-9_]{1,48}$")

    suspend fun reportServer(call: ApplicationCall) {
        val report = MetricsApi.receiveReport<MCHServerReport>(call) ?: return
        val row = report.toRow() ?: return MetricsApi.respondError(call, HttpStatusCode.BadRequest, "invalid_body", "Invalid server report")
        queue.offer(row.id, row)
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun stats(call: ApplicationCall) =
        MetricsApi.respondCached(call, "MCH stats", "public, max-age=600") { MCHStatsCache.get() }

    suspend fun history(call: ApplicationCall) {
        val days = MetricsApi.historyDays(call) ?: return
        MetricsApi.respondCached(call, "MCH history", "public, max-age=1800, stale-while-revalidate=3600") { MCHStatsCache.history(days) }
    }

    /**
     * Counters are clamped instead of rejected: the plugin keeps unsent usage across restarts, a rejected report
     * would be retried with an ever growing value and never succeed
     */
    internal fun MCHServerReport.toRow(): MCHServerRow? {
        val id = MetricsApi.parseId(id) ?: return null
        val platform = platform.lowercase().takeIf { platformRegex.matches(it) } ?: return null
        if (!MetricsApi.validVersion(mcVersion) || !MetricsApi.validVersion(version) || addons < 0) return null
        if (challenges.size > MAX_CHALLENGES || challenges.any { (key, usage) -> !challengeRegex.matches(key) || usage.starts < 0 || usage.minutes < 0 }) return null
        val usage = challenges.filterValues { it.starts > 0 || it.minutes > 0 }
            .mapValues { (_, it) -> MCHUsageDelta(it.starts.coerceAtMost(MAX_STARTS), it.minutes.coerceAtMost(MAX_MINUTES)) }
        return MCHServerRow(id, platform, mcVersion, version, keyConnected, addons.coerceAtMost(MAX_ADDONS), challenges.filterValues { it.active }.keys.toList(), usage)
    }
}
