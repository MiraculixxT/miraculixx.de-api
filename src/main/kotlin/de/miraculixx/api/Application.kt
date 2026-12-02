package de.miraculixx.api

import de.miraculixx.api.debug.configureSecurity
import de.miraculixx.api.debug.configureSockets
import de.miraculixx.api.routes.configureRouting
import de.miraculixx.api.module.stats.Updater
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

val isProduction = System.getenv("PRODUCTION") == "true"
val logger = LoggerFactory.getLogger("MAPI")
val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
    explicitNulls = false
}
val jsonPretty = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
    isLenient = true
    explicitNulls = false
}
val client = HttpClient(CIO) {
    install(ContentNegotiation) {
        json(json)
    }
    // No defaults, requests keep CIO's 15 s unless they set their own timeout (slow upstreams like Modrinth analytics)
    install(HttpTimeout)
}

fun main(args: Array<String>) {
    io.ktor.server.cio.EngineMain.main(args)
}

fun Application.module() {
    Updater.updateAll()
    configureLimiting()
    configureRouting()

    // Debug
    configureSecurity()
    configureSockets()
}
