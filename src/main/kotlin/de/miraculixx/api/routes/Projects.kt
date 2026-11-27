package de.miraculixx.api.routes

import de.miraculixx.api.module.projects.ProjectsApi
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Routing.routingProjects() {
    route("projects") {
        get("minecraft") {
            ProjectsApi.minecraft(call)
        }
    }
}
