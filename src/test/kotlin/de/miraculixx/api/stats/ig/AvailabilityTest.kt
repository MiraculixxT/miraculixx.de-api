package de.miraculixx.api.stats.ig

import de.miraculixx.api.module.stats.ig.Availability
import de.miraculixx.api.module.stats.ig.AvailabilitySpan
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class AvailabilityTest {
    private fun day(d: Int) = Instant.parse("2026-10-%02dT01:00:00Z".format(d))

    @Test
    fun `week start is previous or same monday`() {
        assertEquals(LocalDate.of(2026, 11, 16), Availability.weekStart(LocalDate.of(2026, 11, 22)))
        assertEquals(LocalDate.of(2026, 11, 16), Availability.weekStart(LocalDate.of(2026, 11, 16)))
    }

    @Test
    fun `only weeks with daily rows are compacted`() {
        val compactedMonday = LocalDate.of(2026, 10, 5).atStartOfDay()
        val daily = listOf(LocalDateTime.of(2026, 10, 12, 1, 0), LocalDateTime.of(2026, 10, 13, 1, 0))
        assertEquals(listOf(LocalDate.of(2026, 10, 12)), Availability.weeksToCompact(listOf(compactedMonday) + daily))
    }

    @Test
    fun `spans merge equal runs and keep partial weeks`() {
        val week = Instant.parse("2026-09-28T00:00:00Z")
        val snapshots = listOf(
            Availability.Snapshot(week, 7),
            Availability.Snapshot(day(5), 1),
            Availability.Snapshot(day(6), 1),
            Availability.Snapshot(day(7), 1),
            Availability.Snapshot(day(8), 1)
        )
        val inStock = mapOf(week to 3, day(5) to 1, day(6) to 1)

        assertEquals(
            listOf(
                AvailabilitySpan(week.toString(), day(5).toString(), 3, 7),
                AvailabilitySpan(day(5).toString(), day(7).toString(), 2, 2),
                AvailabilitySpan(day(7).toString(), day(9).toString(), 0, 2)
            ),
            Availability.spans(snapshots, inStock)
        )
    }

    @Test
    fun `snapshots before first appearance are ignored`() {
        val snapshots = listOf(Availability.Snapshot(day(1), 1), Availability.Snapshot(day(2), 1))
        assertEquals(
            listOf(AvailabilitySpan(day(2).toString(), day(3).toString(), 1, 1)),
            Availability.spans(snapshots, mapOf(day(2) to 1))
        )
    }
}
