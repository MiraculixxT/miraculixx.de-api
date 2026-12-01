package de.miraculixx.api.module.stats

import de.miraculixx.api.module.stats.ig.Gathering
import de.miraculixx.api.module.stats.ig.IGStatsApi
import de.miraculixx.api.module.stats.ig.SQLInstant
import de.miraculixx.api.module.stats.vm.SQLVeinminer
import de.miraculixx.api.module.stats.vm.VMIngest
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
        VMIngest.start(schedulerScope)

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