package de.miraculixx.api.stats.vm

import de.miraculixx.api.json
import de.miraculixx.api.module.stats.vm.VMClientReport
import de.miraculixx.api.module.stats.vm.VMPlatform
import de.miraculixx.api.module.stats.vm.VMServerReport
import de.miraculixx.api.module.stats.vm.VMStatsApi
import de.miraculixx.api.module.stats.vm.vmProfileHash
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class VMReportTest {
    private val serverBody = """
        {
          "id": "9f3c2a1b4d5e6f70",
          "platform": "fabric",
          "integrated": true,
          "mcVersion": "26.3",
          "version": "2.14.0",
          "enchantVersion": "2.14.0",
          "settings": { "cooldown": "20", "mustSneak": "off", "client.overrides.cooldown": null,
            "dontDisplayUpdatesAndIWillNotAskForSupportBeforeUpdatingISwear": "false" },
          "enchantSettings": { "maxLevel": "1", "treasure": "false" },
          "groups": 12
        }
    """.trimIndent()

    private fun server(body: String = serverBody) = with(VMStatsApi) { json.decodeFromString<VMServerReport>(body).toRow() }
    private fun client(report: VMClientReport) = with(VMStatsApi) { report.toRow() }

    @Test
    fun validServerReportParses() {
        val row = assertNotNull(server())
        assertEquals(0x9f3c2a1b4d5e6f70uL.toLong(), row.id)
        assertEquals(VMPlatform.FABRIC.code, row.platform)
        assertEquals(null, row.settings["client.overrides.cooldown"])
        assertEquals(12, row.groups)
    }

    @Test
    fun invalidServerReportsAreRejected() {
        assertNull(server(serverBody.replace("9f3c2a1b4d5e6f70", "not-an-id")))
        assertNull(server(serverBody.replace("\"fabric\"", "\"forge\"")))
        assertNull(server(serverBody.replace("\"20\"", "\"#minecraft:enchantable/mining\"")))
        assertNull(server(serverBody.replace("\"groups\": 12", "\"groups\": -1")))
        assertNull(server(serverBody.replace("\"settings\": {", "\"settings\": { \"bad key\": \"1\",")))
    }

    @Test
    fun clientReports() {
        assertNotNull(client(VMClientReport("0000000000000001", "neoforge", "26.3", "2.14.0", 7, 2)))
        assertNull(client(VMClientReport("0000000000000001", "paper", "26.3", "2.14.0", 7, 2)))
        assertNull(client(VMClientReport("0000000000000001", "fabric", "26.3", "2.14.0", 2, 3)))
    }

    @Test
    fun profileHashIgnoresOrderButNotScopeOrValues() {
        val a = linkedMapOf("cooldown" to "20", "delay" to null)
        val b = linkedMapOf("delay" to null, "cooldown" to "20")
        assertEquals(vmProfileHash(0, a), vmProfileHash(0, b))
        assertNotEquals(vmProfileHash(0, a), vmProfileHash(1, a))
        assertNotEquals(vmProfileHash(0, a), vmProfileHash(0, mapOf("cooldown" to "20", "delay" to "null")))
        assertEquals(32, vmProfileHash(0, a).length)
    }
}
