package de.miraculixx.api.module.projects

import de.miraculixx.api.client
import de.miraculixx.api.data.apiKeys
import de.miraculixx.api.logger
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class ErrorEnvelope(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String)

@Serializable
data class PlatformProject(
    val id: String,
    val slug: String,
    val name: String,
    val summary: String,
    val icon: String?,
    val downloads: Long,
    val url: String,
    val type: String,
    val loaders: List<String>,
    val updated: String?
)

@Serializable
data class PlatformProfile(
    val url: String,
    val downloads: Long,
    val projectCount: Int,
    val projects: List<PlatformProject>
)

@Serializable
data class MinecraftProjects(
    val downloads: Long,
    val projectCount: Int,
    val modrinth: PlatformProfile?,
    val curseforge: PlatformProfile?,
    val updatedAt: String
)

@Serializable
private data class ModrinthMember(val user: ModrinthUser, val role: String)

@Serializable
private data class ModrinthUser(val id: String, val username: String)

@Serializable
private data class ModrinthProject(
    val id: String,
    val slug: String,
    val title: String,
    val description: String = "",
    @SerialName("icon_url") val iconUrl: String? = null,
    val downloads: Long = 0,
    @SerialName("project_type") val projectType: String = "mod",
    val loaders: List<String> = emptyList(),
    val updated: String? = null,
    val status: String = ""
)

@Serializable
private data class CFEnvelope<T>(val data: T)

@Serializable
private data class CFSearch(val data: List<CFMod>, val pagination: CFPagination)

@Serializable
private data class CFPagination(val index: Int, val pageSize: Int, val resultCount: Int, val totalCount: Int)

@Serializable
private data class CFMod(
    val id: Int,
    val slug: String,
    val name: String,
    val summary: String = "",
    val downloadCount: Double = 0.0,
    val classId: Int? = null,
    val links: CFLinks = CFLinks(),
    val logo: CFLogo? = null,
    val authors: List<CFAuthor> = emptyList(),
    val dateModified: String? = null,
    val latestFilesIndexes: List<CFFileIndex> = emptyList()
)

@Serializable
private data class CFLinks(val websiteUrl: String? = null)

@Serializable
private data class CFLogo(val thumbnailUrl: String? = null)

@Serializable
private data class CFAuthor(val id: Int, val name: String, val url: String = "")

@Serializable
private data class CFFileIndex(val modLoader: Int? = null)

object ProjectsApi {
    // Profiles are resolved through the owner of a known project, so no user ids need configuring
    private const val MODRINTH_ANCHOR = "veinminer"
    private const val CURSEFORGE_ANCHOR = 1556559
    private const val MODRINTH_URL = "https://api.modrinth.com/v2"
    private const val CURSEFORGE_URL = "https://api.curseforge.com/v1"
    private const val USER_AGENT = "MiraculixxT/miraculixx-api (api.miraculixx.de)"
    private const val TTL_MILLIS = 60 * 60 * 1000L
    private const val RETRY_MILLIS = 5 * 60 * 1000L
    private const val CF_PAGE_SIZE = 50
    private const val CF_MAX_PAGES = 10

    @Volatile private var cached: MinecraftProjects? = null
    @Volatile private var nextRefresh = 0L
    private val lock = Mutex()

    suspend fun minecraft(call: ApplicationCall) {
        val payload = current()
            ?: return call.respondApiError(HttpStatusCode.BadGateway, "upstream_error", "Modrinth and CurseForge are unreachable")
        call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=600")
        call.respond(payload)
    }

    private suspend fun current(): MinecraftProjects? {
        if (System.currentTimeMillis() < nextRefresh) return cached
        return lock.withLock {
            if (System.currentTimeMillis() < nextRefresh) return@withLock cached
            val (modrinth, curseforge) = coroutineScope {
                val m = async { runCatching { gatherModrinth() }.onFailure { logger.error("Modrinth profile gathering failed", it) }.getOrNull() }
                val c = async { runCatching { gatherCurseForge() }.onFailure { logger.error("CurseForge profile gathering failed", it) }.getOrNull() }
                m.await() to c.await()
            }
            val complete = modrinth != null && curseforge != null
            nextRefresh = System.currentTimeMillis() + if (complete) TTL_MILLIS else RETRY_MILLIS
            val mr = modrinth ?: cached?.modrinth
            val cf = curseforge ?: cached?.curseforge
            if (mr == null && cf == null) return@withLock cached
            MinecraftProjects(
                downloads = (mr?.downloads ?: 0) + (cf?.downloads ?: 0),
                projectCount = (mr?.projectCount ?: 0) + (cf?.projectCount ?: 0),
                modrinth = mr,
                curseforge = cf,
                updatedAt = Instant.now().toString()
            ).also { cached = it }
        }
    }

    private suspend fun gatherModrinth(): PlatformProfile? {
        val owner = modrinth("$MODRINTH_URL/project/$MODRINTH_ANCHOR/members")?.body<List<ModrinthMember>>()
            ?.firstOrNull { it.role == "Owner" }?.user ?: return null
        val projects = modrinth("$MODRINTH_URL/user/${owner.id}/projects")?.body<List<ModrinthProject>>() ?: return null
        val public = projects.filter { it.status == "approved" || it.status == "archived" }.sortedByDescending { it.downloads }
        return PlatformProfile(
            url = "https://modrinth.com/user/${owner.username}",
            downloads = public.sumOf { it.downloads },
            projectCount = public.size,
            projects = public.map {
                PlatformProject(it.id, it.slug, it.title, it.description, it.iconUrl, it.downloads,
                    "https://modrinth.com/${it.projectType}/${it.slug}", it.projectType, it.loaders, it.updated)
            }
        )
    }

    private suspend fun gatherCurseForge(): PlatformProfile? {
        val author = curseforge("$CURSEFORGE_URL/mods/$CURSEFORGE_ANCHOR")?.body<CFEnvelope<CFMod>>()
            ?.data?.authors?.firstOrNull() ?: return null
        val mods = mutableListOf<CFMod>()
        for (page in 0 until CF_MAX_PAGES) {
            val result = curseforge("$CURSEFORGE_URL/mods/search") {
                parameter("gameId", 432)
                parameter("authorId", author.id)
                parameter("index", page * CF_PAGE_SIZE)
                parameter("pageSize", CF_PAGE_SIZE)
                parameter("sortField", 6)
                parameter("sortOrder", "desc")
            }?.body<CFSearch>() ?: return null
            mods += result.data
            if (result.data.size < CF_PAGE_SIZE || mods.size >= result.pagination.totalCount) break
        }
        // Guard against the filter being ignored upstream, which would count foreign projects
        val own = mods.filter { mod -> mod.authors.any { it.id == author.id } }.distinctBy { it.id }.sortedByDescending { it.downloadCount }
        return PlatformProfile(
            url = author.url.ifBlank { "https://www.curseforge.com/members/${author.name.lowercase()}" },
            downloads = own.sumOf { it.downloadCount.toLong() },
            projectCount = own.size,
            projects = own.map {
                PlatformProject(it.id.toString(), it.slug, it.name, it.summary, it.logo?.thumbnailUrl, it.downloadCount.toLong(),
                    it.links.websiteUrl ?: "https://www.curseforge.com/minecraft/${it.slug}", cfType(it.classId),
                    it.latestFilesIndexes.mapNotNull { f -> cfLoader(f.modLoader) }.distinct(), it.dateModified)
            }
        )
    }

    private fun cfType(classId: Int?) = when (classId) {
        5 -> "plugin"
        6 -> "mod"
        12 -> "resourcepack"
        17 -> "world"
        4471 -> "modpack"
        6552 -> "shader"
        6945 -> "datapack"
        else -> "other"
    }

    private fun cfLoader(id: Int?) = when (id) {
        1 -> "forge"
        4 -> "fabric"
        5 -> "quilt"
        6 -> "neoforge"
        else -> null
    }

    private suspend fun modrinth(url: String) = request(url, "Modrinth") { header(HttpHeaders.UserAgent, USER_AGENT) }

    private suspend fun curseforge(url: String, block: HttpRequestBuilder.() -> Unit = {}) = request(url, "CurseForge") {
        header("x-api-key", apiKeys.cf_key)
        block()
    }

    private suspend fun request(url: String, name: String, block: HttpRequestBuilder.() -> Unit): HttpResponse? {
        val response = try {
            client.get(url) {
                header(HttpHeaders.Accept, "application/json")
                block()
            }
        } catch (e: Exception) {
            logger.error("Failed to reach $name API", e)
            return null
        }
        if (!response.status.isSuccess()) {
            logger.error("$name API returned ${response.status} for $url - ${response.bodyAsText().take(300)}")
            return null
        }
        return response
    }

    private suspend fun ApplicationCall.respondApiError(status: HttpStatusCode, code: String, message: String) {
        respond(status, ErrorEnvelope(ErrorDetail(code, message)))
    }
}
