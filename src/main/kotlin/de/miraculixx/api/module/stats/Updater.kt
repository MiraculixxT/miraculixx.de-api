package de.miraculixx.api.module.stats

import de.miraculixx.api.module.stats.ig.Gathering
import de.miraculixx.api.module.stats.ig.IGStatsApi
import de.miraculixx.api.module.stats.ig.SQLInstant
import de.miraculixx.api.module.stats.mc.MCStatsApi
import de.miraculixx.api.module.stats.mc.ModrinthAnalytics
import de.miraculixx.api.module.stats.mch.MCHStatsCache
import de.miraculixx.api.module.stats.mch.SQLChallenge
import de.miraculixx.api.module.stats.metrics.MetricsIngest
import de.miraculixx.api.module.stats.vm.SQLVeinminer
import de.miraculixx.api.module.stats.vm.VMStatsCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

object Updater {
    val logger = LoggerFactory.getLogger("Stats")
    private val schedulerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)
    // Jobs share SQLInstant's single connection, so their transactions must never interleave
    private val jobLock = Mutex()
    val isBusy get() = jobLock.isLocked

    fun updateAll() {
        if (!started.compareAndSet(false, true)) {
            logger.info(">> Daily updater already started")
            return
        }

        SQLInstant
        MetricsIngest.start(schedulerScope)

        schedulerScope.launch {
            jobLock.withLock {
                try {
                    SQLInstant.backfillRollup()
                } catch (exception: Exception) {
                    logger.error(">> IG rollup backfill failed", exception)
                }
                warmCache()
            }
        }

        // Modrinth analytics live in memory only, refreshed hourly and served from cache in between
        schedulerScope.launch {
            while (isActive) {
                val refreshed = try {
                    ModrinthAnalytics.refresh().also { if (it) MCStatsApi.warmDefaults() }
                } catch (exception: Exception) {
                    logger.error(">> Modrinth analytics refresh failed", exception)
                    false
                }
                delay(if (refreshed) 60.minutes else 5.minutes)
            }
        }

        schedulerScope.launch {
            val zone = ZoneId.systemDefault()
            logger.info(">> Daily updater started (runs at 01:00 in {})", zone)
            while (isActive) {
                val now = ZonedDateTime.now(zone)
                val nextRun = nextRunAtOne(now)
                val waitMillis = Duration.between(now, nextRun).toMillis().coerceAtLeast(0)
                logger.info(">> Next stats update scheduled for {}", nextRun)
                delay(waitMillis.milliseconds)

                runFullUpdate()
                runVMCleanup()
                runMCHCleanup()
            }
        }
    }

    suspend fun runFullUpdate() = jobLock.withLock {
        try {
            Gathering.refreshInstantGaming()
            logger.info(">> Finished daily stats update")
        } catch (exception: Exception) {
            logger.error(">> Daily stats update failed", exception)
        }
        compactAndWarm()
    }

    suspend fun runCompaction() = jobLock.withLock { compactAndWarm() }

    // Own connection and lock in SQLVeinminer, independent of jobLock
    private suspend fun runVMCleanup() {
        try {
            SQLVeinminer.cleanup()
            SQLVeinminer.snapshotMcVersions()
            VMStatsCache.invalidate()
        } catch (exception: Throwable) {
            logger.error(">> VM metrics cleanup failed", exception)
        }
    }

    private suspend fun runMCHCleanup() {
        try {
            SQLChallenge.cleanup()
            SQLChallenge.snapshot()
            MCHStatsCache.invalidate()
        } catch (exception: Throwable) {
            logger.error(">> MCH metrics cleanup failed", exception)
        }
    }

    private val recalcLock = Mutex()
    val isRecalculating get() = recalcLock.isLocked

    /** Admin: snapshot today's Minecraft version usage (replacing an earlier one of today) and reload the Modrinth analytics */
    suspend fun recalcMcToday(): String = recalcLock.withLock {
        val versions = SQLVeinminer.snapshotMcVersions(daysAgo = 0)
        VMStatsCache.invalidate()
        val mchVersions = runCatching { SQLChallenge.snapshot(daysAgo = 0) }.onFailure { logger.error(">> MCH snapshot failed", it) }.getOrNull()
        MCHStatsCache.invalidate()
        val refreshed = try {
            ModrinthAnalytics.refresh().also { if (it) MCStatsApi.warmDefaults() }
        } catch (exception: Exception) {
            logger.error(">> Modrinth analytics refresh failed", exception)
            false
        }
        listOf(
            versions?.let { "Usage snapshot of today written ($it Minecraft versions)" } ?: "Usage snapshot failed, see the server log",
            mchVersions?.let { "MChallenge snapshot of today written ($it Minecraft versions)" } ?: "MChallenge snapshot failed, see the server log",
            if (refreshed) "Modrinth analytics reloaded" else "Modrinth analytics reload failed, the last data stays served",
        ).joinToString(". ")
    }

    private suspend fun compactAndWarm() {
        try {
            SQLInstant.compactOldSnapshots()
        } catch (exception: Exception) {
            logger.error(">> IG snapshot compaction failed", exception)
        }
        warmCache()
    }

    private suspend fun warmCache() {
        try {
            IGStatsApi.warmDefaults()
            logger.info(">> IG cache warmed")
        } catch (exception: Exception) {
            logger.error(">> IG cache warm-up failed", exception)
        }
    }

    private fun nextRunAtOne(now: ZonedDateTime): ZonedDateTime {
        var candidate = now.toLocalDate().atTime(LocalTime.of(1, 0)).atZone(now.zone)
        if (!now.isBefore(candidate)) candidate = candidate.plusDays(1)
        return candidate
    }
}