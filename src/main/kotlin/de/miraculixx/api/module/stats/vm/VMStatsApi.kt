package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.module.stats.metrics.MetricsApi
import de.miraculixx.api.module.stats.metrics.MetricsHistorySeries
import de.miraculixx.api.module.stats.metrics.MetricsRange
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

/** Stable DB codes, the wire value is the lowercase name */
enum class VMPlatform(val code: Int, val server: Boolean, val client: Boolean) {
    PAPER(0, true, false),
    FOLIA(1, true, false),
    PURPUR(2, true, false),
    FABRIC(3, true, true),
    NEOFORGE(4, true, true);

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun parse(raw: String) = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        fun nameOf(code: Int) = byCode[code]?.name?.lowercase() ?: "unknown"
    }
}

/** Documented VeinMiner defaults as reported (string form). Keys without one fall back to their most common value */
internal val VM_DEFAULTS = mapOf(
    "mustSneak" to "off", "cooldown" to "20", "delay" to "0", "maxChain" to "100", "needCorrectTool" to "true",
    "searchRadius" to "1", "permissionRestricted" to "false", "mergeItemDrops" to "false",
    "decreaseDurability" to "true", "miningSpeedModifier" to "0.0", "hungerPerBlock" to "0.0", "separateGroupMining" to "false",
    "minEnchantLevel" to "1",
)

/** Reported but left out of the stats and the default config check */
internal val VM_HIDDEN_SETTINGS = setOf("autoUpdate", "dontDisplayUpdatesAndIWillNotAskForSupportBeforeUpdatingISwear")

/** Per player overrides the client addon may apply, unset = server value */
internal const val VM_OVERRIDE_PREFIX = "client.overrides."

internal val VM_ENCHANT_DEFAULTS = mapOf(
    "maxLevel" to "1", "weight" to "1", "minCost" to "15", "minCostPerLevel" to "0", "maxCost" to "65", "maxCostPerLevel" to "0",
    "anvilCost" to "7", "supportedItems" to "#minecraft:enchantable/mining", "inEnchantingTable" to "true", "tradeable" to "true",
    "lootable" to "true", "treasure" to "false",
)

@Serializable
data class VMServerReport(
    val id: String,
    val platform: String,
    val integrated: Boolean = false,
    val mcVersion: String,
    val version: String,
    val enchantVersion: String? = null,
    val settings: Map<String, String?>,
    val enchantSettings: Map<String, String?>? = null,
    val groups: Int,
)

@Serializable
data class VMClientReport(
    val id: String,
    val platform: String,
    val mcVersion: String,
    val version: String,
    val patterns: Int,
    val whitelistPatterns: Int,
)

data class VMServerRow(
    val id: Long,
    val platform: Int,
    val integrated: Boolean,
    val mcVersion: String,
    val version: String,
    val enchantVersion: String?,
    val settings: Map<String, String?>,
    val enchantSettings: Map<String, String?>?,
    val groups: Int,
)

data class VMClientRow(
    val id: Long,
    val platform: Int,
    val mcVersion: String,
    val version: String,
    val patterns: Int,
    val whitelistPatterns: Int,
)

/** Servers per platform, Minecraft version and VeinMiner version */
@Serializable
data class VMBuild(val platform: String, val mcVersion: String, val version: String, val installs: Int)

@Serializable
data class VMServerStats(
    val total: Int,
    val integrated: Int,
    val platforms: Map<String, Int>,
    val mcVersions: Map<String, Int>,
    val versions: Map<String, Int>,
    val enchantVersions: Map<String, Int>,
    val groups: MetricsRange,
    /** Servers whose every base setting is unset or equals its default ([settingDefaults]) */
    val defaultConfig: Int,
    /** Servers that set none of the client.overrides.* settings */
    val overridesDefault: Int,
    /** key -> default value: documented default, otherwise the most common value */
    val settingDefaults: Map<String, String>,
    val enchantDefaults: Map<String, String>,
    /** Sorted by installs descending */
    val builds: List<VMBuild>,
    /** key -> raw value ("null" = unset) -> installs. Percentage base is the sum of one key's values */
    val settings: Map<String, Map<String, Int>>,
    val enchantSettings: Map<String, Map<String, Int>>,
)

@Serializable
data class VMClientStats(
    val total: Int,
    val platforms: Map<String, Int>,
    val mcVersions: Map<String, Int>,
    val versions: Map<String, Int>,
    val patterns: MetricsRange,
    val whitelistPatterns: MetricsRange,
)

@Serializable
data class VMStatsResponse(
    val generatedAt: String,
    val servers: VMServerStats,
    val clients: VMClientStats,
)

@Serializable
data class VMHistoryResponse(
    val generatedAt: String,
    val days: List<String>,
    /** Aligned to days, sorted by installs on the latest day */
    val versions: List<MetricsHistorySeries>,
)

object VMStatsApi {
    private const val MAX_SETTINGS = 64
    private const val MAX_COUNT = 10_000
    private val keyRegex = Regex("^[A-Za-z][A-Za-z0-9.]{0,95}$")
    private val valueRegex = Regex("^[A-Za-z0-9.+_-]{0,32}$")

    suspend fun reportServer(call: ApplicationCall) {
        val report = MetricsApi.receiveReport<VMServerReport>(call) ?: return
        val row = report.toRow() ?: return MetricsApi.respondError(call, HttpStatusCode.BadRequest, "invalid_body", "Invalid server report")
        VMIngest.offer(row)
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun reportClient(call: ApplicationCall) {
        val report = MetricsApi.receiveReport<VMClientReport>(call) ?: return
        val row = report.toRow() ?: return MetricsApi.respondError(call, HttpStatusCode.BadRequest, "invalid_body", "Invalid client report")
        VMIngest.offer(row)
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun stats(call: ApplicationCall) =
        MetricsApi.respondCached(call, "VM stats", "public, max-age=600") { VMStatsCache.get() }

    suspend fun history(call: ApplicationCall) {
        val days = MetricsApi.historyDays(call) ?: return
        MetricsApi.respondCached(call, "VM history", "public, max-age=1800, stale-while-revalidate=3600") { VMStatsCache.history(days) }
    }

    private fun validSettings(settings: Map<String, String?>?) = settings == null ||
        settings.size in 1..MAX_SETTINGS && settings.all { (key, value) -> keyRegex.matches(key) && (value == null || valueRegex.matches(value)) }

    internal fun VMServerReport.toRow(): VMServerRow? {
        val id = MetricsApi.parseId(id) ?: return null
        val platform = VMPlatform.parse(platform)?.takeIf { it.server } ?: return null
        if (!MetricsApi.validVersion(mcVersion) || !MetricsApi.validVersion(version) || !MetricsApi.validVersion(enchantVersion)) return null
        if (settings.isEmpty() || !validSettings(settings) || !validSettings(enchantSettings) || groups !in 0..MAX_COUNT) return null
        return VMServerRow(id, platform.code, integrated, mcVersion, version, enchantVersion, settings, enchantSettings, groups)
    }

    internal fun VMClientReport.toRow(): VMClientRow? {
        val id = MetricsApi.parseId(id) ?: return null
        val platform = VMPlatform.parse(platform)?.takeIf { it.client } ?: return null
        if (!MetricsApi.validVersion(mcVersion) || !MetricsApi.validVersion(version)) return null
        if (patterns !in 0..MAX_COUNT || whitelistPatterns !in 0..patterns) return null
        return VMClientRow(id, platform.code, mcVersion, version, patterns, whitelistPatterns)
    }
}
