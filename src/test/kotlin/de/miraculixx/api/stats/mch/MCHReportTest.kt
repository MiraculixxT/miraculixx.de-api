package de.miraculixx.api.stats.mch

import de.miraculixx.api.json
import de.miraculixx.api.module.stats.mch.MCHServerReport
import de.miraculixx.api.module.stats.mch.MCHStatsApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MCHReportTest {
    private val body = """
        {
          "id": "9f3c2a1b4d5e6f70",
          "platform": "Paper",
          "mcVersion": "26.3",
          "version": "136",
          "keyConnected": true,
          "addons": 2,
          "challenges": {
            "FLY": { "active": true, "starts": 3, "minutes": 95 },
            "RIVALS_COLLECT": { "starts": 1, "minutes": 40 },
            "SNAKE": { "active": true }
          }
        }
    """.trimIndent()

    private fun row(raw: String = body) = with(MCHStatsApi) { json.decodeFromString<MCHServerReport>(raw).toRow() }

    @Test
    fun validReportParses() {
        val row = assertNotNull(row())
        assertEquals(0x9f3c2a1b4d5e6f70uL.toLong(), row.id)
        assertEquals("paper", row.platform)
        assertEquals(setOf("FLY", "SNAKE"), row.active.toSet())
        assertEquals(setOf("FLY", "RIVALS_COLLECT"), row.usage.keys)
        assertEquals(95, row.usage.getValue("FLY").minutes)
    }

    @Test
    fun countersAreClampedNotRejected() {
        val row = assertNotNull(row(body.replace("\"minutes\": 95", "\"minutes\": 99999999")))
        assertEquals(1_000_000, row.usage.getValue("FLY").minutes)
    }

    @Test
    fun invalidReportsAreRejected() {
        assertNull(row(body.replace("9f3c2a1b4d5e6f70", "xyz")))
        assertNull(row(body.replace("\"FLY\"", "\"fly; DROP\"")))
        assertNull(row(body.replace("\"starts\": 3", "\"starts\": -1")))
        assertNull(row(body.replace("\"Paper\"", "\"Paper Spigot\"")))
    }
}
