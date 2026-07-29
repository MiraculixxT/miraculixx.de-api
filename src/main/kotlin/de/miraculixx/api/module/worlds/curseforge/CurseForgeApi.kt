package de.miraculixx.api.module.worlds.curseforge

import de.miraculixx.api.client
import de.miraculixx.api.data.apiKeys
import de.miraculixx.api.json
import de.miraculixx.api.logger
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

@Serializable
data class ErrorEnvelope(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String)

@Serializable
enum class CurseForgeSort(val sortField: Int, val sortOrder: String) {
    @SerialName("downloads") Downloads(6, "desc"),
    @SerialName("date") Date(3, "desc"),
    @SerialName("relevancy") Relevancy(4, "asc")
}

private data class SearchRequest(
    val query: String,
    val index: Int,
    val limit: Int,
    val sort: CurseForgeSort,
    val category: Int?,
    val versions: List<String>
)

object CurseForgeApi {
    private const val SEARCH_URL = "https://api.curseforge.com/v1/mods/search"
    private const val MOD_URL = "https://api.curseforge.com/v1/mods"
    private const val GAME_ID = 432 // Minecraft
    private const val CLASS_ID = 17 // Worlds
    private const val MAX_PAGE_SIZE = 50
    private const val MAX_OFFSET = 10_000

    suspend fun search(call: ApplicationCall) {
        val query = call.request.queryParameters["q"]?.trim().orEmpty()

        val indexRaw = call.request.queryParameters["index"]
        val index = if (indexRaw == null) 0 else indexRaw.toIntOrNull()
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid index value")
        if (index < 0) return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "index must be positive")

        val limitRaw = call.request.queryParameters["limit"]
        val limit = if (limitRaw == null) 20 else limitRaw.toIntOrNull()
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid limit value")
        if (limit < 1) return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "limit must be at least 1")

        val sort = when (call.request.queryParameters["sortBy"]?.trim()?.lowercase()) {
            null, "", "relevancy" -> CurseForgeSort.Relevancy
            "downloads" -> CurseForgeSort.Downloads
            "date" -> CurseForgeSort.Date
            else -> return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid sortBy value")
        }

        val categoryRaw = call.request.queryParameters["filterCategory"]?.trim()?.takeIf { it.isNotEmpty() }
        val category = if (categoryRaw == null) null else categoryRaw.toIntOrNull()
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid filterCategory value, expected a CurseForge category id")

        val versions = call.request.queryParameters["filterVersion"].orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        val pageSize = limit.coerceAtMost(MAX_PAGE_SIZE)
        if (index + pageSize > MAX_OFFSET) {
            return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "index + limit must not exceed $MAX_OFFSET")
        }

        val request = SearchRequest(query, index, pageSize, sort, category, versions)
        val key = listOf(
            request.query.lowercase(),
            request.index.toString(),
            request.limit.toString(),
            request.sort.name,
            request.category?.toString() ?: "all",
            request.versions.sorted().joinToString(",")
        ).joinToString("|")

        val payload = CurseForgeCache.remember("search", key) { fetch(request) }
            ?: return call.respondApiError(HttpStatusCode.BadGateway, "upstream_error", "CurseForge API request failed")

        call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
        call.respond(payload)
    }

    suspend fun detail(call: ApplicationCall) {
        val id = call.parameters["id"]?.toIntOrNull()
            ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_query", "Invalid world id, expected a CurseForge project id")

        var result: Fetched? = null
        val payload = CurseForgeCache.remember("detail", id.toString()) {
            fetchDetail(id).also { result = it }.let { (it as? Fetched.Ok)?.body }
        }
        if (payload == null) {
            return if (result is Fetched.NotFound) {
                call.respondApiError(HttpStatusCode.NotFound, "not_found", "No CurseForge world found for id=$id")
            } else {
                call.respondApiError(HttpStatusCode.BadGateway, "upstream_error", "CurseForge API request failed")
            }
        }

        call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
        call.respond(payload)
    }

    private sealed interface Fetched {
        data class Ok(val body: JsonElement) : Fetched
        data object NotFound : Fetched
        data object Failed : Fetched
    }

    private suspend fun fetchDetail(id: Int): Fetched {
        val mod = fetchJson("$MOD_URL/$id")
        if (mod !is Fetched.Ok) return mod
        val description = fetchJson("$MOD_URL/$id/description")
        if (description !is Fetched.Ok) return description

        return runCatching {
            Fetched.Ok(
                JsonObject(
                    mapOf(
                        "data" to mod.body.jsonObject.getValue("data"),
                        "description" to description.body.jsonObject.getValue("data")
                    )
                )
            )
        }.getOrElse {
            logger.error("Unexpected CurseForge detail payload for id=$id", it)
            Fetched.Failed
        }
    }

    private suspend fun fetch(request: SearchRequest): JsonElement? {
        val result = fetchJson(SEARCH_URL) {
            parameter("gameId", GAME_ID)
            parameter("classId", CLASS_ID)
            parameter("index", request.index)
            parameter("pageSize", request.limit)
            parameter("sortField", request.sort.sortField)
            parameter("sortOrder", request.sort.sortOrder)
            if (request.query.isNotEmpty()) parameter("searchFilter", request.query)
            if (request.category != null) parameter("categoryId", request.category)
            if (request.versions.isNotEmpty()) parameter("gameVersions", JsonArray(request.versions.map(::JsonPrimitive)).toString())
        }
        return (result as? Fetched.Ok)?.body
    }

    private suspend fun fetchJson(url: String, block: HttpRequestBuilder.() -> Unit = {}): Fetched {
        val response = try {
            client.get(url) {
                header("x-api-key", apiKeys.cf_key)
                header("Accept", "application/json")
                block()
            }
        } catch (e: Exception) {
            logger.error("Failed to reach CurseForge API", e)
            return Fetched.Failed
        }

        val body = response.bodyAsText()
        if (response.status == HttpStatusCode.NotFound) return Fetched.NotFound
        if (!response.status.isSuccess()) {
            logger.error("CurseForge API returned ${response.status} - $body")
            return Fetched.Failed
        }
        return runCatching { Fetched.Ok(json.parseToJsonElement(body)) }.getOrElse {
            logger.error("Failed to parse CurseForge response", it)
            Fetched.Failed
        }
    }

    private suspend fun ApplicationCall.respondApiError(status: HttpStatusCode, code: String, message: String) {
        respond(status, ErrorEnvelope(ErrorDetail(code, message)))
    }
}
