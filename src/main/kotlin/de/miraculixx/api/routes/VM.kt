package de.miraculixx.api.routes

import de.miraculixx.api.module.stats.vm.VMStatsApi
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Routing.routingVM() {
    route("vm/metrics") {
        post("server") {
            VMStatsApi.reportServer(call)
        }

        post("client") {
            VMStatsApi.reportClient(call)
        }

        get("stats") {
            VMStatsApi.stats(call)
        }

        get("history") {
            VMStatsApi.history(call)
        }
    }
}
