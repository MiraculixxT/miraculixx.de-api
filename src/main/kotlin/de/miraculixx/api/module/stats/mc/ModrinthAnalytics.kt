package de.miraculixx.api.module.stats.mc

import de.miraculixx.api.client
import de.miraculixx.api.data.apiKeys
import de.miraculixx.api.module.projects.ProjectsApi
import de.miraculixx.api.module.stats.Updater
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Serializable
private data class AnalyticsRequest(
    @SerialName("time_range") val timeRange: AnalyticsTimeRange,
    @SerialName("return_metrics") val returnMetrics: AnalyticsMetrics,
)

@Serializable
private data class AnalyticsTimeRange(val start: String, val end: String, val resolution: AnalyticsResolution)

@Serializable
private data class AnalyticsResolution(val slices: Int)

@Serializable
private data class AnalyticsMetrics(@SerialName("project_downloads") val projectDownloads: AnalyticsDownloads)

@Serializable
private data class AnalyticsDownloads(@SerialName("bucket_by") val bucketBy: List<String>)

@Serializable
private data class AnalyticsResponse(
    val metrics: List<List<AnalyticsEntry>> = emptyList(),
    val projects: Map<String, AnalyticsProject> = emptyMap(),
)

@Serializable
private data class AnalyticsEntry(
    @SerialName("source_project") val sourceProject: String,
    @SerialName("metric_kind") val metricKind: String = "downloads",
    @SerialName("version_id") val versionId: String? = null,
    val downloads: Long = 0,
)

@Serializable
private data class ModrinthVersion(
    val id: String,
    @SerialName("game_versions") val gameVersions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(),
)

/** Newest supported Minecraft version and platform family of one file version */
private data class FileVersion(val mcVersion: String, val platform: String)

@Serializable
private data class GameVersionTag(val version: String)

@Serializable
private data class AnalyticsProject(
    val slug: String? = null,
    val name: String? = null,
    val title: String? = null,
    @SerialName("icon_url") val iconUrl: String? = null,
)

data class MCProjectMeta(val id: String, val slug: String?, val name: String, val icon: String?)

/** Daily downloads of the last [days] UTC days (today included, still partial), per project and Minecraft version / platform */
class MCDownloadData(
    val generatedAt: Instant,
    val start: LocalDate,
    val days: Int,
    val projects: List<MCProjectMeta>,
    val series: Map<String, Map<String, LongArray>>,
    val platforms: Map<String, Map<String, LongArray>>,
)

/**
 * Pulls one year of daily downloads from Modrinth's analytics (POST /v3/analytics, PAT with the ANALYTICS scope).
 * Without project_ids Modrinth answers for every owned project. Held in memory, a failed refresh keeps the last result.
 *
 * Modrinth's own game_version bucket is empty for ~96% of downloads, so downloads are bucketed by version_id instead
 * and each file version counts for the newest Minecraft version it supports (order from /v2/tag/game_version).
 */
object ModrinthAnalytics {
    private const val URL = "https://api.modrinth.com/v3/analytics"
    private const val API = "https://api.modrinth.com/v2"
    private const val USER_AGENT = "MiraculixxT/miraculixx-api (api.miraculixx.de)"
    const val DAYS = 365
    const val UNKNOWN_VERSION = "unknown"
    const val UNKNOWN_PLATFORM = "unknown"
    private const val TIMEOUT_MILLIS = 120_000L
    private const val VERSION_CHUNK = 100
    private val UNKNOWN_FILE = FileVersion(UNKNOWN_VERSION, UNKNOWN_PLATFORM)

    // Loader -> platform family, first match wins. Plugin files list every Bukkit fork, multi loader mods the main one first
    private val PLATFORMS = listOf(
        "neoforge" to "neoforge", "forge" to "forge", "fabric" to "fabric", "quilt" to "fabric",
        "paper" to "paper", "purpur" to "paper", "folia" to "paper", "spigot" to "paper", "bukkit" to "paper",
        "velocity" to "velocity", "bungeecord" to "bungeecord", "waterfall" to "bungeecord",
        "datapack" to "datapack", "minecraft" to "vanilla",
    )

    // Published versions practically never change their game versions, so lookups survive refreshes
    private val versionCache = HashMap<String, FileVersion>()

    private val lock = Mutex()
    @Volatile var data: MCDownloadData? = null
        private set
    @Volatile var generation = 0L
        private set

    // Keeps requests from hammering Modrinth while nothing is cached yet and the token or upstream is broken
    private const val RETRY_MILLIS = 5 * 60 * 1000L
    @Volatile private var failedAt = 0L

    suspend fun get(): MCDownloadData? = data ?: if (System.currentTimeMillis() - failedAt < RETRY_MILLIS) null
        else lock.withLock { data ?: load() }

    /** @return true when fresh data was stored */
    suspend fun refresh(): Boolean = lock.withLock { load() != null }

    private suspend fun load(): MCDownloadData? {
        val fresh = fetch() ?: return null.also { failedAt = System.currentTimeMillis() }
        publish(fresh)
        return fresh
    }

    private fun publish(fresh: MCDownloadData) {
        data = fresh
        generation++
    }

    private suspend fun fetch(): MCDownloadData? {
        if (apiKeys.md_key.isBlank() || apiKeys.md_key == "<key>") {
            Updater.logger.warn("Modrinth analytics skipped, md_key is not configured")
            return null
        }
        val today = LocalDate.now(ZoneOffset.UTC)
        val start = today.minusDays(DAYS - 1L)
        val request = AnalyticsRequest(
            AnalyticsTimeRange(start.atStartOfDay().toInstant(ZoneOffset.UTC).toString(),
                today.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toString(), AnalyticsResolution(DAYS)),
            // Without project_id Modrinth merges all projects into one entry with an empty source_project
            AnalyticsMetrics(AnalyticsDownloads(listOf("project_id", "version_id"))),
        )
        val started = System.currentTimeMillis()
        val response = try {
            client.post(URL) {
                // A year of daily slices is a heavy query upstream, far beyond CIO's 15 s default
                timeout {
                    requestTimeoutMillis = TIMEOUT_MILLIS
                    socketTimeoutMillis = TIMEOUT_MILLIS
                }
                header(HttpHeaders.UserAgent, USER_AGENT)
                header(HttpHeaders.Authorization, apiKeys.md_key)
                contentType(ContentType.Application.Json)
                setBody(request)
            }
        } catch (exception: Exception) {
            Updater.logger.error("Failed to reach Modrinth analytics after {} ms", System.currentTimeMillis() - started, exception)
            return null
        }
        if (!response.status.isSuccess()) {
            Updater.logger.error("Modrinth analytics returned {} - {}", response.status, response.bodyAsText().take(300))
            return null
        }
        val body = runCatching { response.body<AnalyticsResponse>() }
            .onFailure { Updater.logger.error("Modrinth analytics response could not be decoded", it) }
            .getOrNull() ?: return null

        val versionIds = body.metrics.flatMapTo(HashSet()) { slice -> slice.mapNotNull { it.versionId } }
        val files = resolveVersions(versionIds) ?: return null
        val series = HashMap<String, HashMap<String, LongArray>>()
        val platforms = HashMap<String, HashMap<String, LongArray>>()
        body.metrics.take(DAYS).forEachIndexed { day, slice ->
            slice.forEach { entry ->
                if (entry.metricKind != "downloads" || entry.downloads <= 0) return@forEach
                val file = entry.versionId?.let(files::get) ?: UNKNOWN_FILE
                series.getOrPut(entry.sourceProject) { HashMap() }.getOrPut(file.mcVersion) { LongArray(DAYS) }[day] += entry.downloads
                platforms.getOrPut(entry.sourceProject) { HashMap() }.getOrPut(file.platform) { LongArray(DAYS) }[day] += entry.downloads
            }
        }
        Updater.logger.info("Modrinth analytics fetched in {} ms ({} file versions)", System.currentTimeMillis() - started, versionIds.size)

        // Drafts and unlisted projects are owned too, only publicly listed ones are shown once that list is known
        val public = ProjectsApi.current()?.modrinth?.projects?.associateBy { it.id }
        val projects = series.keys.mapNotNull { id ->
            val listed = public?.get(id)
            if (public != null && listed == null) return@mapNotNull null
            val meta = body.projects[id]
            MCProjectMeta(id, listed?.slug ?: meta?.slug, listed?.name ?: meta?.name ?: meta?.title ?: meta?.slug ?: id, listed?.icon ?: meta?.iconUrl)
        }
        Updater.logger.info("Modrinth analytics loaded {} projects over {} days", projects.size, DAYS)
        return MCDownloadData(Instant.now(), start, DAYS, projects, projects.associate { it.id to series.getValue(it.id) },
            projects.associate { it.id to platforms.getValue(it.id) })
    }

    /** File version id -> newest supported Minecraft version and platform, null when a lookup fails (the refresh is then dropped) */
    private suspend fun resolveVersions(ids: Set<String>): Map<String, FileVersion>? {
        val missing = ids.filter { it !in versionCache }
        if (missing.isEmpty()) return versionCache
        val order = get<List<GameVersionTag>>("$API/tag/game_version")
            ?.withIndex()?.associate { (index, tag) -> tag.version to index } ?: return null
        for (chunk in missing.chunked(VERSION_CHUNK)) {
            val versions = get<List<ModrinthVersion>>("$API/versions") {
                parameter("ids", chunk.joinToString(",", "[", "]") { "\"$it\"" })
            } ?: return null
            versions.forEach { version ->
                versionCache[version.id] = FileVersion(
                    version.gameVersions.minByOrNull { order[it] ?: Int.MAX_VALUE } ?: UNKNOWN_VERSION,
                    PLATFORMS.firstOrNull { it.first in version.loaders }?.second ?: version.loaders.firstOrNull() ?: UNKNOWN_PLATFORM,
                )
            }
            // Deleted versions are not returned, keep them from being looked up on every refresh
            chunk.forEach { versionCache.putIfAbsent(it, UNKNOWN_FILE) }
        }
        return versionCache
    }

    private suspend inline fun <reified T> get(url: String, crossinline block: HttpRequestBuilder.() -> Unit = {}): T? = try {
        val response = client.get(url) {
            header(HttpHeaders.UserAgent, USER_AGENT)
            block()
        }
        if (response.status.isSuccess()) response.body<T>()
        else null.also { Updater.logger.error("Modrinth {} returned {} - {}", url, response.status, response.bodyAsText().take(300)) }
    } catch (exception: Exception) {
        Updater.logger.error("Failed to load {}", url, exception)
        null
    }
}
