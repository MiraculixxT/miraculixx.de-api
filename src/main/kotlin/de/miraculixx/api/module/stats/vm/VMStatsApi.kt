package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.json
import de.miraculixx.api.module.stats.Updater
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

@Serializable
data class ErrorEnvelope(val error: ErrorDetail)

@Serializable
data class ErrorDetail(val code: String, val message: String)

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

@Serializable
data class VMRange(val min: Int, val max: Int, val avg: Double)

@Serializable
data class VMServerStats(
    val total: Int,
    val integrated: Int,
    val platforms: Map<String, Int>,
    val mcVersions: Map<String, Int>,
    val versions: Map<String, Int>,
    val enchantVersions: Map<String, Int>,
    val groups: VMRange,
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
    val patterns: VMRange,
    val whitelistPatterns: VMRange,
)

@Serializable
data class VMStatsResponse(
    val generatedAt: String,
    val servers: VMServerStats,
    val clients: VMClientStats,
)

object VMStatsApi {
    private const val MAX_BODY = 16 * 1024L
    private const val MAX_SETTINGS = 64
    private const val MAX_COUNT = 10_000
    private val versionRegex = Regex("^[0-9A-Za-z.+_-]{1,32}$")
    private val keyRegex = Regex("^[A-Za-z][A-Za-z0-9.]{0,95}$")
    private val valueRegex = Regex("^[A-Za-z0-9.+_-]{0,32}$")

    suspend fun reportServer(call: ApplicationCall) {
        val report = call.receiveReport<VMServerReport>() ?: return
        val row = report.toRow() ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_body", "Invalid server report")
        VMIngest.offer(row)
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun reportClient(call: ApplicationCall) {
        val report = call.receiveReport<VMClientReport>() ?: return
        val row = report.toRow() ?: return call.respondApiError(HttpStatusCode.BadRequest, "invalid_body", "Invalid client report")
        VMIngest.offer(row)
        call.respond(HttpStatusCode.NoContent)
    }

    suspend fun stats(call: ApplicationCall) {
        val stats = try {
            VMStatsCache.get()
        } catch (exception: Exception) {
            Updater.logger.error("VM stats computation failed", exception)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            return call.respondApiError(HttpStatusCode.ServiceUnavailable, "unavailable", "Stats are currently unavailable")
        }
        call.response.header(HttpHeaders.CacheControl, "public, max-age=600")
        call.respond(stats)
    }

    internal fun parseId(raw: String): Long? = if (raw.length == 16) raw.toULongOrNull(16)?.toLong() else null

    private fun validVersion(raw: String?) = raw == null || versionRegex.matches(raw)

    private fun validSettings(settings: Map<String, String?>?) = settings == null ||
        settings.size in 1..MAX_SETTINGS && settings.all { (key, value) -> keyRegex.matches(key) && (value == null || valueRegex.matches(value)) }

    internal fun VMServerReport.toRow(): VMServerRow? {
        val id = parseId(id) ?: return null
        val platform = VMPlatform.parse(platform)?.takeIf { it.server } ?: return null
        if (!validVersion(mcVersion) || !validVersion(version) || !validVersion(enchantVersion)) return null
        if (settings.isEmpty() || !validSettings(settings) || !validSettings(enchantSettings) || groups !in 0..MAX_COUNT) return null
        return VMServerRow(id, platform.code, integrated, mcVersion, version, enchantVersion, settings, enchantSettings, groups)
    }

    internal fun VMClientReport.toRow(): VMClientRow? {
        val id = parseId(id) ?: return null
        val platform = VMPlatform.parse(platform)?.takeIf { it.client } ?: return null
        if (!validVersion(mcVersion) || !validVersion(version)) return null
        if (patterns !in 0..MAX_COUNT || whitelistPatterns !in 0..patterns) return null
        return VMClientRow(id, platform.code, mcVersion, version, patterns, whitelistPatterns)
    }

    private suspend inline fun <reified T> ApplicationCall.receiveReport(): T? {
        response.header(HttpHeaders.CacheControl, "no-store")
        val length = request.contentLength()
            ?: return respondApiError(HttpStatusCode.LengthRequired, "invalid_body", "Content-Length is required").let { null }
        if (length > MAX_BODY) return respondApiError(HttpStatusCode.PayloadTooLarge, "invalid_body", "Report is too large").let { null }
        return runCatching { json.decodeFromString<T>(receiveText()) }.getOrNull()
            ?: respondApiError(HttpStatusCode.BadRequest, "invalid_body", "Malformed report").let { null }
    }

    private suspend fun ApplicationCall.respondApiError(status: HttpStatusCode, code: String, message: String) {
        respond(status, ErrorEnvelope(ErrorDetail(code, message)))
    }
}
