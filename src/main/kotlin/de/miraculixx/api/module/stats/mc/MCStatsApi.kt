package de.miraculixx.api.module.stats.mc

import de.miraculixx.api.json
import de.miraculixx.api.jsonPretty
import de.miraculixx.api.utils.load
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.Path
import kotlin.io.path.writeText

@Serializable
data class ErrorEnvelope(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String)

@Serializable
data class MCCount(val key: String, val downloads: Long)

@Serializable
data class MCSeries(val key: String, val name: String, val slug: String? = null, val icon: String? = null, val total: Long, val points: List<Long>)

@Serializable
data class MCDownloadsResponse(
    val generatedAt: String,
    /** First day of points, UTC. One point per day, the last one is today and still partial */
    val from: String,
    val to: String,
    val total: Long,
    /** Downloads per Minecraft version over the range for the selected project, ignoring the gameVersion filter */
    val gameVersions: List<MCCount>,
    /** Downloads per platform family (fabric, paper, neoforge, ...) over the range for the selected project, ignoring the gameVersion filter */
    val platforms: List<MCCount>,
    /** Sorted by total descending, series without downloads are omitted */
    val series: List<MCSeries>,
)

enum class MCGroupBy(val wire: String) {
    Project("project"),
    GameVersion("gameVersion");

    companion object {
        fun parse(raw: String?) = if (raw == null) Project else entries.firstOrNull { it.wire == raw }
    }
}

/** Projects listed in the frontend's project rail, in order. Stored in config/mc-stats.json, no default value: the global json would drop it */
@Serializable
data class MCRailConfig(val visible: List<String>)

private data class DownloadsRequest(val days: Int, val gameVersion: String?, val projects: List<MCProjectMeta>?, val groupBy: MCGroupBy)

object MCStatsApi {
    val RANGES = setOf(7, 30, 90, 180, 365)
    private const val DEFAULT_RANGE = 90
    private val versionRegex = Regex("^[0-9A-Za-z.+_-]{1,32}$")
    private val projectRegex = Regex("^[0-9A-Za-z_-]{1,64}$")
    private const val MAX_PROJECTS = 10
    private const val MAX_RAIL = 50
    private val cache = ConcurrentHashMap<String, MCDownloadsResponse>()
    @Volatile private var cachedGeneration = -1L
    private val railFile = Path("config/mc-stats.json")
    @Volatile private var rail = railFile.load(MCRailConfig(listOf("veinminer")))

    suspend fun rail(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "public, max-age=60")
        call.respond(rail)
    }

    suspend fun saveRail(call: ApplicationCall) {
        val body = runCatching { json.decodeFromString(MCRailConfig.serializer(), call.receiveText()) }.getOrNull()
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_body", "Expected {\"visible\": [slug, ...]}")
        val visible = body.visible.map { it.trim().lowercase() }.distinct()
        if (visible.size > MAX_RAIL || visible.any { !projectRegex.matches(it) })
            return call.respondApiError(HttpStatusCode.BadRequest, "invalid_body", "At most $MAX_RAIL valid project slugs")
        rail = MCRailConfig(visible)
        railFile.writeText(jsonPretty.encodeToString(MCRailConfig.serializer(), rail))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(rail)
    }

    suspend fun downloads(call: ApplicationCall) {
        val data = ModrinthAnalytics.get() ?: return call.unavailable()
        val request = parse(call, data) ?: return
        call.response.header(HttpHeaders.CacheControl, "public, max-age=600, stale-while-revalidate=3600")
        call.respond(downloadsResponse(data, request))
    }

    /** Pre-fills the cache for the frontend defaults: global per project and every project page per Minecraft version */
    fun warmDefaults() {
        val data = ModrinthAnalytics.data ?: return
        downloadsResponse(data, DownloadsRequest(DEFAULT_RANGE, null, null, MCGroupBy.Project))
        data.projects.forEach { downloadsResponse(data, DownloadsRequest(DEFAULT_RANGE, null, listOf(it), MCGroupBy.GameVersion)) }
    }

    private fun downloadsResponse(data: MCDownloadData, request: DownloadsRequest): MCDownloadsResponse {
        val generation = ModrinthAnalytics.generation
        val key = listOf(generation, request.days, request.gameVersion, request.projects?.joinToString(",") { it.id }, request.groupBy).joinToString("|")
        cache[key]?.let { return it }
        if (cache.size > 2000 || cachedGeneration != generation) {
            cache.clear()
            cachedGeneration = generation
        }
        return compute(data, request).also { cache[key] = it }
    }

    private fun compute(data: MCDownloadData, request: DownloadsRequest): MCDownloadsResponse {
        val offset = data.days - request.days
        val projects = request.projects ?: data.projects
        val versionTotals = HashMap<String, Long>()
        val platformTotals = HashMap<String, Long>()
        val grouped = LinkedHashMap<String, LongArray>()
        projects.forEach { project ->
            data.series[project.id]?.forEach { (version, daily) ->
                val slice = daily.copyOfRange(offset, data.days)
                val sum = slice.sum()
                if (sum == 0L) return@forEach
                versionTotals.merge(version, sum, Long::plus)
                if (request.gameVersion != null && request.gameVersion != version) return@forEach
                val target = grouped.getOrPut(if (request.groupBy == MCGroupBy.Project) project.id else version) { LongArray(request.days) }
                slice.forEachIndexed { index, value -> target[index] += value }
            }
        }
        projects.forEach { project ->
            data.platforms[project.id]?.forEach { (platform, daily) ->
                val sum = (offset until data.days).sumOf { daily[it] }
                if (sum > 0) platformTotals.merge(platform, sum, Long::plus)
            }
        }
        val meta = data.projects.associateBy { it.id }
        val series = grouped.map { (key, points) ->
            val project = if (request.groupBy == MCGroupBy.Project) meta[key] else null
            MCSeries(key, project?.name ?: key, project?.slug, project?.icon, points.sum(), points.toList())
        }.filter { it.total > 0 }.sortedByDescending { it.total }
        return MCDownloadsResponse(
            generatedAt = data.generatedAt.toString(),
            from = data.start.plusDays(offset.toLong()).toString(),
            to = data.start.plusDays(data.days - 1L).toString(),
            total = series.sumOf { it.total },
            gameVersions = versionTotals.entries.sortedByDescending { it.value }.map { MCCount(it.key, it.value) },
            platforms = platformTotals.entries.sortedByDescending { it.value }.map { MCCount(it.key, it.value) },
            series = series,
        )
    }

    private suspend fun parse(call: ApplicationCall, data: MCDownloadData): DownloadsRequest? {
        val params = call.request.queryParameters
        val days = params["days"]?.let { raw -> raw.toIntOrNull()?.takeIf { it in RANGES }
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "days must be one of ${RANGES.joinToString()}").let { null } }
            ?: DEFAULT_RANGE
        val gameVersion = params["gameVersion"]?.takeIf { it.isNotEmpty() && it != "all" }?.let {
            if (!versionRegex.matches(it)) return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid gameVersion").let { null }
            it
        }
        // Comma separated, several projects are combined into one scope (e.g. a mod and its addons)
        val projects = params["project"]?.takeIf { it.isNotEmpty() }?.split(",")?.let { list ->
            if (list.size > MAX_PROJECTS || list.any { !projectRegex.matches(it) })
                return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid project, at most $MAX_PROJECTS comma separated").let { null }
            list.map { raw ->
                data.projects.firstOrNull { it.id == raw || it.slug.equals(raw, ignoreCase = true) }
                    ?: return call.respondApiError(HttpStatusCode.NotFound, "unknown_project", "No downloads tracked for $raw").let { null }
            }.distinctBy { it.id }.sortedBy { it.id }
        }
        val groupBy = MCGroupBy.parse(params["groupBy"])
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "groupBy must be project or gameVersion").let { null }
        return DownloadsRequest(days, gameVersion, projects, groupBy)
    }

    private suspend fun ApplicationCall.unavailable() =
        respondApiError(HttpStatusCode.ServiceUnavailable, "unavailable", "Modrinth analytics are currently unavailable")

    private suspend fun ApplicationCall.respondApiError(status: HttpStatusCode, code: String, message: String) {
        response.header(HttpHeaders.CacheControl, "no-store")
        respond(status, ErrorEnvelope(ErrorDetail(code, message)))
    }
}
