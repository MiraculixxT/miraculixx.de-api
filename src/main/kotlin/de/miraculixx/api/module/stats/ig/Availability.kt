package de.miraculixx.api.module.stats.ig

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters

object Availability {
    data class Snapshot(val ts: Instant, val samples: Int)

    fun weekStart(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** Weeks (by Monday) that still hold rows other than their single compacted Monday 00:00 row. */
    fun weeksToCompact(snapshots: List<LocalDateTime>): List<LocalDate> =
        snapshots.groupBy { weekStart(it.toLocalDate()) }
            .filterValues { list -> list.any { it != weekStart(it.toLocalDate()).atStartOfDay() } }
            .keys.sorted()

    /**
     * Walks every snapshot from the game's first appearance on and merges runs of fully in / fully out of stock.
     * Partially available (compacted) weeks stay separate so their ratio is kept.
     */
    fun spans(snapshots: List<Snapshot>, inStock: Map<Instant, Int>): List<AvailabilitySpan> {
        val firstSeen = inStock.keys.minOrNull() ?: return emptyList()
        val tracked = snapshots.filter { !it.ts.isBefore(firstSeen) }.sortedBy { it.ts }
        val spans = mutableListOf<AvailabilitySpan>()
        tracked.forEachIndexed { index, snapshot ->
            val end = tracked.getOrNull(index + 1)?.ts
                ?: snapshot.ts.plus(Duration.ofDays(if (snapshot.samples > 1) 7 else 1))
            val days = (inStock[snapshot.ts] ?: 0).coerceAtMost(snapshot.samples)
            val last = spans.lastOrNull()
            val full = days == 0 || days == snapshot.samples
            if (full && last != null && last.isFull() && (last.inStock == 0) == (days == 0)) {
                spans[spans.lastIndex] = last.copy(to = end.toString(), inStock = last.inStock + days, tracked = last.tracked + snapshot.samples)
            } else {
                spans += AvailabilitySpan(snapshot.ts.toString(), end.toString(), days, snapshot.samples)
            }
        }
        return spans
    }

    private fun AvailabilitySpan.isFull() = inStock == 0 || inStock == tracked
}
