package de.miraculixx.api.module.worlds.curseforge

import java.util.concurrent.ConcurrentHashMap

object CurseForgeCache {
    private const val TTL_MILLIS = 60 * 60 * 1000L
    private const val MAX_ENTRIES = 1000

    private data class CacheEntry(val value: Any?, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    fun invalidateAll() = cache.clear()

    @Suppress("UNCHECKED_CAST")
    suspend fun <T> remember(endpoint: String, key: String, compute: suspend () -> T): T {
        val cacheKey = "$endpoint|$key"
        val now = System.currentTimeMillis()
        val cached = cache[cacheKey]
        if (cached != null && cached.expiresAt > now) return cached.value as T

        val computed = compute()
        if (computed == null) return null as T // never cache a failed upstream call
        if (cache.size > MAX_ENTRIES) cache.clear()
        cache[cacheKey] = CacheEntry(computed, now + TTL_MILLIS)
        return computed
    }
}
