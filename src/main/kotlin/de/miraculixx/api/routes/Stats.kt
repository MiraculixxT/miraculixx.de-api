package de.miraculixx.api.routes

import de.miraculixx.api.data.Authentication
import de.miraculixx.api.module.stats.ig.IGStatsApi
import de.miraculixx.api.module.stats.Updater
import de.miraculixx.api.module.stats.mc.MCStatsApi
import de.miraculixx.api.module.stats.ig.IGStatsCache
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val admins = listOf(341998118574751745)

private suspend fun RoutingContext.isStatsAdmin(): Boolean {
    val session = call.request.header("Authorization")?.let { Authentication.getSession(it) }
    if (session == null || !admins.contains(session.id)) {
        respondUnauthorized()
        return false
    }
    return true
}

fun Routing.routingStats() {
    route("stats") {

        get("admin") {
            val token = call.request.header("Authorization") ?: return@get respondUnauthorized()
            val session = Authentication.getSession(token) ?: return@get respondUnauthorized()
            if (!admins.contains(session.id)) return@get respondUnauthorized() // Admin only
            call.respond(HttpStatusCode.OK, "You are an admin Pog")
        }

        // Trigger a full update for all stats
        post("force-update") {
            val token = call.request.header("Authorization") ?: return@post respondUnauthorized()
            val session = Authentication.getSession(token) ?: return@post respondUnauthorized()
            if (!admins.contains(session.id)) return@post respondUnauthorized() // Admin only
            if (Updater.isBusy) return@post call.respond(HttpStatusCode.Conflict, "An update or compaction is already running")
            CoroutineScope(Dispatchers.Default).launch {
                Updater.runFullUpdate()
            }
            call.respond(HttpStatusCode.OK, "Triggered full update")
        }

        // Compact snapshots older than a month into weekly rows, without scraping a new snapshot
        post("compact") {
            val token = call.request.header("Authorization") ?: return@post respondUnauthorized()
            val session = Authentication.getSession(token) ?: return@post respondUnauthorized()
            if (!admins.contains(session.id)) return@post respondUnauthorized() // Admin only
            if (Updater.isBusy) return@post call.respond(HttpStatusCode.Conflict, "An update or compaction is already running")
            CoroutineScope(Dispatchers.Default).launch {
                Updater.runCompaction()
            }
            call.respond(HttpStatusCode.OK, "Triggered compaction")
        }

        post("refresh-cache") {
            val token = call.request.header("Authorization") ?: return@post respondUnauthorized()
            val session = Authentication.getSession(token) ?: return@post respondUnauthorized()
            if (!admins.contains(session.id)) return@post respondUnauthorized() // Admin only
            IGStatsCache.invalidateAll()
            call.respond(HttpStatusCode.OK, "Refreshed cache")
        }

        route("ig") {
            get("meta") {
                IGStatsApi.meta(call)
            }

            get("overview") {
                IGStatsApi.overview(call)
            }

            get("games") {
                IGStatsApi.games(call)
            }

            get("games/history") {
                IGStatsApi.history(call)
            }
        }

        route("mc") {
            get("downloads") {
                MCStatsApi.downloads(call)
            }

            get("rail") {
                MCStatsApi.rail(call)
            }

            put("rail") {
                if (!isStatsAdmin()) return@put
                MCStatsApi.saveRail(call)
            }

            // Synchronous, the Modrinth reload can take up to two minutes
            post("recalc") {
                if (!isStatsAdmin()) return@post
                if (Updater.isRecalculating) return@post call.respond(HttpStatusCode.Conflict, "A recalculation is already running")
                call.respond(HttpStatusCode.OK, Updater.recalcMcToday())
            }
        }
    }
}
