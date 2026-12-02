package de.miraculixx.api

import io.github.flaxoos.ktor.server.plugins.ratelimiter.RateLimiting
import io.github.flaxoos.ktor.server.plugins.ratelimiter.implementations.TokenBucket
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*
import kotlin.time.Duration.Companion.seconds

fun Application.configureLimiting() {
    install(CORS) {
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Put)
        allowHeaders { true } // Allow any headers
        allowHost("miraculixx.de", listOf("http", "https", "ws", "wss"))
        allowHost("localhost:3000", listOf("http", "https", "ws", "wss"))
        // anyHost()
    }

    install(RateLimiting) {
        // Mod reports share one caller key behind a proxy (same host + Java user agent), they are buffered and deduplicated instead
        excludePaths = setOf(Regex("(vm/metrics|metrics/vm)/(server|client)"), Regex("metrics/mch/server"))
        rateLimiter {
            type = TokenBucket::class
            capacity = 100
            rate = 10.seconds
        }
    }
}
