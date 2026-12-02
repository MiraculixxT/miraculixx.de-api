package de.miraculixx.api.routes

import de.miraculixx.api.module.stats.mch.MCHStatsApi
import de.miraculixx.api.module.stats.vm.VMStatsApi
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Routing.routingMetrics() {
    route("metrics") {
        // Veinminer metrics
        route("vm") { vmRoutes() }

        // MChallenge metrics
        route("mch") {
            post("server") { MCHStatsApi.reportServer(call) }
            get("stats") { MCHStatsApi.stats(call) }
            get("history") { MCHStatsApi.history(call) }
        }
    }

    // Kept for legacy, will be removed at some point
    route("vm/metrics") { vmRoutes() }
}

private fun Route.vmRoutes() {
    post("server") { VMStatsApi.reportServer(call) }
    post("client") { VMStatsApi.reportClient(call) }
    get("stats") { VMStatsApi.stats(call) }
    get("history") { VMStatsApi.history(call) }
}
