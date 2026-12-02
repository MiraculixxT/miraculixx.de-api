package de.miraculixx.api.module.stats.metrics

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

@Serializable
data class MetricsRange(val min: Int, val max: Int, val avg: Double)

@Serializable
data class MetricsHistorySeries(val version: String, val installs: List<Int>)

/** Request handling shared by every project's metrics endpoints */
object MetricsApi {
    val HISTORY_RANGES = setOf(30, 90, 180, 365, 3650)
    const val MAX_BODY = 16 * 1024L
    private val versionRegex = Regex("^[0-9A-Za-z.+_-]{1,32}$")

    fun parseId(raw: String): Long? = if (raw.length == 16) raw.toULongOrNull(16)?.toLong() else null

    fun validVersion(raw: String?) = raw == null || versionRegex.matches(raw)

    /** Validates size and body, responds the error itself and returns null on failure */
    suspend inline fun <reified T> receiveReport(call: ApplicationCall): T? {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val length = call.request.contentLength()
            ?: return respondError(call, HttpStatusCode.LengthRequired, "invalid_body", "Content-Length is required").let { null }
        if (length > MAX_BODY) return respondError(call, HttpStatusCode.PayloadTooLarge, "invalid_body", "Report is too large").let { null }
        return runCatching { json.decodeFromString<T>(call.receiveText()) }.getOrNull()
            ?: respondError(call, HttpStatusCode.BadRequest, "invalid_body", "Malformed report").let { null }
    }

    /** Parses ?days= against [HISTORY_RANGES] (default 365), responds the error itself and returns null on failure */
    suspend fun historyDays(call: ApplicationCall): Int? {
        val raw = call.request.queryParameters["days"] ?: return 365
        return raw.toIntOrNull()?.takeIf { it in HISTORY_RANGES }
            ?: respondError(call, HttpStatusCode.BadRequest, "invalid_query", "days must be one of ${HISTORY_RANGES.joinToString()}").let { null }
    }

    /** Responds [compute] with [cacheControl], or 503 after logging the failure */
    suspend inline fun <reified T : Any> respondCached(call: ApplicationCall, name: String, cacheControl: String, compute: () -> T) {
        val result = try {
            compute()
        } catch (exception: Exception) {
            Updater.logger.error("{} computation failed", name, exception)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            return respondError(call, HttpStatusCode.ServiceUnavailable, "unavailable", "Metrics are currently unavailable")
        }
        call.response.header(HttpHeaders.CacheControl, cacheControl)
        call.respond(result)
    }

    suspend fun respondError(call: ApplicationCall, status: HttpStatusCode, code: String, message: String) {
        call.respond(status, ErrorEnvelope(ErrorDetail(code, message)))
    }
}
