package de.miraculixx.api.routes

import de.miraculixx.api.module.worlds.curseforge.CurseForgeApi
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Routing.routingWorlds() {
    route("worlds") {

        get("curseforge/search") {
            CurseForgeApi.search(call)
        }

        get("curseforge/detail/{id}") {
            CurseForgeApi.detail(call)
        }
    }
}
