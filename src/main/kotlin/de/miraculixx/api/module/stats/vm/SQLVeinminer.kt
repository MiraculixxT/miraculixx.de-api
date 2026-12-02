package de.miraculixx.api.module.stats.vm

import de.miraculixx.api.module.stats.metrics.MetricsDatabase
import de.miraculixx.api.module.stats.metrics.MetricsHistorySeries
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.sql.Types
import java.time.Instant
import java.util.HexFormat

private val hex = HexFormat.of()

/** Identical settings (same scope, same entries) always produce the same profile hash */
internal fun vmProfileHash(scope: Int, settings: Map<String, String?>): String {
    val canonical = settings.toSortedMap().entries.joinToString("\n", prefix = "$scope\n") { (key, value) -> "$key=${value ?: "\u0000"}" }
    return hex.formatHex(MessageDigest.getInstance("MD5").digest(canonical.encodeToByteArray()))
}

object SQLVeinminer : MetricsDatabase("vm", 3) {
    private const val DICT_MC = 0
    private const val DICT_VERSION = 1
    private const val DICT_KEY = 2
    private const val SCOPE_BASE = 0
    private const val SCOPE_ENCHANT = 1
    private const val MAX_CACHED_PROFILES = 200_000

    private val profileCache = HashMap<String, Int>()

    override fun beforeTransaction() {
        if (profileCache.size > MAX_CACHED_PROFILES) profileCache.clear()
    }

    override fun clearCaches() {
        super.clearCaches()
        profileCache.clear()
    }

    @OptIn(InternalAPI::class)
    suspend fun saveServers(rows: List<VMServerRow>) = transaction("servers", rows.size) {
        val mc = resolveDict(DICT_MC, rows.map { it.mcVersion })
        val versions = resolveDict(DICT_VERSION, rows.flatMap { listOfNotNull(it.version, it.enchantVersion) })
        val base = resolveProfiles(SCOPE_BASE, rows.map { it.settings })
        val enchant = resolveProfiles(SCOPE_ENCHANT, rows.map { it.enchantSettings })
        buildStatement(
            """
                INSERT INTO vm_server (
                    id, platform, integrated, mc_version, version, enchant_version, base_profile, enchant_profile, group_count, last_seen
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CURDATE())
                ON DUPLICATE KEY UPDATE
                    platform = VALUES(platform),
                    integrated = VALUES(integrated),
                    mc_version = VALUES(mc_version),
                    version = VALUES(version),
                    enchant_version = VALUES(enchant_version),
                    base_profile = VALUES(base_profile),
                    enchant_profile = VALUES(enchant_profile),
                    group_count = VALUES(group_count),
                    last_seen = VALUES(last_seen)
            """.trimIndent()
        ).use { statement ->
            rows.forEachIndexed { index, row ->
                statement.setLong(1, row.id)
                statement.setInt(2, row.platform)
                statement.setBoolean(3, row.integrated)
                statement.setInt(4, mc.getValue(row.mcVersion))
                statement.setInt(5, versions.getValue(row.version))
                statement.setNullableInt(6, row.enchantVersion?.let(versions::getValue))
                statement.setInt(7, base[index]!!)
                statement.setNullableInt(8, enchant[index])
                statement.setInt(9, row.groups)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    @OptIn(InternalAPI::class)
    suspend fun saveClients(rows: List<VMClientRow>) = transaction("clients", rows.size) {
        val mc = resolveDict(DICT_MC, rows.map { it.mcVersion })
        val versions = resolveDict(DICT_VERSION, rows.map { it.version })
        buildStatement(
            """
                INSERT INTO vm_client (
                    id, platform, mc_version, version, pattern_count, whitelist_count, last_seen
                ) VALUES (?, ?, ?, ?, ?, ?, CURDATE())
                ON DUPLICATE KEY UPDATE
                    platform = VALUES(platform),
                    mc_version = VALUES(mc_version),
                    version = VALUES(version),
                    pattern_count = VALUES(pattern_count),
                    whitelist_count = VALUES(whitelist_count),
                    last_seen = VALUES(last_seen)
            """.trimIndent()
        ).use { statement ->
            rows.forEach { row ->
                statement.setLong(1, row.id)
                statement.setInt(2, row.platform)
                statement.setInt(3, mc.getValue(row.mcVersion))
                statement.setInt(4, versions.getValue(row.version))
                statement.setInt(5, row.patterns)
                statement.setInt(6, row.whitelistPatterns)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /** Streams every install once and aggregates in memory, no secondary index is needed for reads */
    suspend fun fetchStats(): VMStatsResponse = lock.withLock {
        val names = dictNames()
        val name = { id: Int -> names[id] ?: "unknown" }

        var servers = 0
        var integrated = 0
        val platforms = HashMap<Int, Int>()
        val mcVersions = HashMap<Int, Int>()
        val versions = HashMap<Int, Int>()
        val enchantVersions = HashMap<Int, Int>()
        val baseProfiles = HashMap<Int, Int>()
        val enchantProfiles = HashMap<Int, Int>()
        val groups = RangeAccumulator()
        val builds = HashMap<Triple<Int, Int, Int>, Int>()
        query("SELECT platform, integrated, mc_version, version, enchant_version, base_profile, enchant_profile, group_count FROM vm_server") { rs ->
            servers++
            if (rs.getBoolean(2)) integrated++
            platforms.increment(rs.getInt(1))
            mcVersions.increment(rs.getInt(3))
            versions.increment(rs.getInt(4))
            builds.merge(Triple(rs.getInt(1), rs.getInt(3), rs.getInt(4)), 1, Int::plus)
            rs.getInt(5).takeUnless { rs.wasNull() }?.let { enchantVersions.increment(it) }
            baseProfiles.increment(rs.getInt(6))
            rs.getInt(7).takeUnless { rs.wasNull() }?.let { enchantProfiles.increment(it) }
            groups.add(rs.getInt(8))
        }

        // Profile hashes include the scope, so a profile id only ever appears in one of both columns
        val baseSettings = HashMap<String, HashMap<String, Int>>()
        val enchantSettings = HashMap<String, HashMap<String, Int>>()
        val baseEntries = HashMap<Int, MutableList<Pair<String, String>>>()
        query("SELECT profile_id, key_id, value FROM vm_profile_setting") { rs ->
            val profile = rs.getInt(1)
            val target = if (profile in baseProfiles) baseSettings else if (profile in enchantProfiles) enchantSettings else return@query
            val weight = baseProfiles[profile] ?: enchantProfiles.getValue(profile)
            val key = names[rs.getInt(2)] ?: return@query
            if (target === baseSettings && key in VM_HIDDEN_SETTINGS) return@query
            val value = rs.getString(3) ?: "null"
            target.getOrPut(key) { HashMap() }.merge(value, weight, Int::plus)
            if (target === baseSettings) baseEntries.getOrPut(profile) { ArrayList() } += key to value
        }
        // Reports carry explicit values, keys without a documented default use their most common value
        val defaults = baseSettings.mapValues { (key, counts) -> VM_DEFAULTS[key] ?: counts.maxBy { it.value }.key }
        val enchantDefaults = enchantSettings.mapValues { (key, counts) -> VM_ENCHANT_DEFAULTS[key] ?: counts.maxBy { it.value }.key }
        val defaultConfig = baseProfiles.entries.sumOf { (profile, weight) ->
            if (baseEntries[profile].orEmpty().all { (key, value) -> value == "null" || defaults[key] == value }) weight else 0
        }
        val overridesDefault = baseProfiles.entries.sumOf { (profile, weight) ->
            if (baseEntries[profile].orEmpty().all { (key, value) -> !key.startsWith(VM_OVERRIDE_PREFIX) || value == "null" }) weight else 0
        }

        var clients = 0
        val clientPlatforms = HashMap<Int, Int>()
        val clientMcVersions = HashMap<Int, Int>()
        val clientVersions = HashMap<Int, Int>()
        val patterns = RangeAccumulator()
        val whitelistPatterns = RangeAccumulator()
        query("SELECT platform, mc_version, version, pattern_count, whitelist_count FROM vm_client") { rs ->
            clients++
            clientPlatforms.increment(rs.getInt(1))
            clientMcVersions.increment(rs.getInt(2))
            clientVersions.increment(rs.getInt(3))
            patterns.add(rs.getInt(4))
            whitelistPatterns.add(rs.getInt(5))
        }

        VMStatsResponse(
            generatedAt = Instant.now().toString(),
            servers = VMServerStats(
                total = servers,
                integrated = integrated,
                platforms = platforms.named(VMPlatform.Companion::nameOf),
                mcVersions = mcVersions.named(name),
                versions = versions.named(name),
                enchantVersions = enchantVersions.named(name),
                groups = groups.result(),
                defaultConfig = defaultConfig,
                overridesDefault = overridesDefault,
                settingDefaults = defaults.toSortedMap(),
                enchantDefaults = enchantDefaults.toSortedMap(),
                builds = builds.map { (key, installs) -> VMBuild(VMPlatform.nameOf(key.first), name(key.second), name(key.third), installs) }
                    .sortedByDescending { it.installs },
                settings = baseSettings.toSortedMap().mapValues { it.value.sortedByCount() },
                enchantSettings = enchantSettings.toSortedMap().mapValues { it.value.sortedByCount() },
            ),
            clients = VMClientStats(
                total = clients,
                platforms = clientPlatforms.named(VMPlatform.Companion::nameOf),
                mcVersions = clientMcVersions.named(name),
                versions = clientVersions.named(name),
                patterns = patterns.result(),
                whitelistPatterns = whitelistPatterns.result(),
            ),
        )
    }

    /** Deletes installs unseen for [keepDays] days, then every profile and dictionary entry nothing references anymore */
    suspend fun cleanup(keepDays: Int = 30) = lock.withLock {
        try {
            val installs = listOf("vm_server", "vm_client").sumOf { table ->
                deleteChunked("DELETE FROM $table WHERE last_seen < CURDATE() - INTERVAL $keepDays DAY LIMIT $DELETE_CHUNK")
            }
            val profiles = update(
                """
                    DELETE p FROM vm_profile p
                    LEFT JOIN (
                        SELECT base_profile AS id FROM vm_server
                        UNION SELECT enchant_profile FROM vm_server WHERE enchant_profile IS NOT NULL
                    ) used ON used.id = p.id
                    WHERE used.id IS NULL
                """.trimIndent()
            )
            update("DELETE s FROM vm_profile_setting s LEFT JOIN vm_profile p ON p.id = s.profile_id WHERE p.id IS NULL")
            val entries = update(
                """
                    DELETE d FROM vm_dict d
                    LEFT JOIN (
                        SELECT mc_version AS id FROM vm_server
                        UNION SELECT version FROM vm_server
                        UNION SELECT enchant_version FROM vm_server WHERE enchant_version IS NOT NULL
                        UNION SELECT mc_version FROM vm_client
                        UNION SELECT version FROM vm_client
                        UNION SELECT key_id FROM vm_profile_setting
                    ) used ON used.id = d.id
                    WHERE used.id IS NULL
                """.trimIndent()
            )
            logger.info("VM cleanup removed {} installs, {} profiles, {} dictionary entries", installs, profiles, entries)
        } catch (exception: Exception) {
            logger.error("VM cleanup failed", exception)
        }
        clearCaches()
    }

    /**
     * Stores the active installs (servers + clients) per Minecraft version for the day [daysAgo] days back, run after [cleanup].
     * Keeps the version string, not the dict id: dict entries are deleted once unused, the history is kept forever.
     * Idempotent, a rerun replaces that day's rows. Returns the number of versions written, null on failure.
     */
    suspend fun snapshotMcVersions(daysAgo: Int = 1): Int? = lock.withLock {
        lockedTransaction("Minecraft version history") {
            // Replaces the day as a whole, versions that are gone since an earlier run must not linger
            update("DELETE FROM vm_mc_history WHERE day = CURDATE() - INTERVAL $daysAgo DAY")
            update(
                """
                    INSERT INTO vm_mc_history (day, mc_version, installs)
                    SELECT CURDATE() - INTERVAL $daysAgo DAY, d.value, SUM(used.installs)
                    FROM (
                        SELECT mc_version, COUNT(*) AS installs FROM vm_server GROUP BY mc_version
                        UNION ALL
                        SELECT mc_version, COUNT(*) FROM vm_client GROUP BY mc_version
                    ) used
                    JOIN vm_dict d ON d.id = used.mc_version
                    GROUP BY d.value
                    ON DUPLICATE KEY UPDATE installs = VALUES(installs)
                """.trimIndent()
            )
        }?.also { logger.info("VM Minecraft version history updated ({} versions, {} days ago)", it, daysAgo) }
    }

    /** Active installs per Minecraft version and day, only days with a snapshot are listed so gaps never read as drops */
    @OptIn(InternalAPI::class)
    suspend fun fetchMcHistory(days: Int): VMHistoryResponse = lock.withLock {
        val byDay = sortedMapOf<String, HashMap<String, Int>>()
        buildStatement("SELECT day, mc_version, installs FROM vm_mc_history WHERE day >= CURDATE() - INTERVAL ? DAY").use { statement ->
            statement.setInt(1, days)
            statement.executeQuery().use { rs -> while (rs.next()) byDay.getOrPut(rs.getDate(1).toLocalDate().toString()) { HashMap() }[rs.getString(2)] = rs.getInt(3) }
        }
        val latest = byDay.values.lastOrNull().orEmpty()
        val versions = byDay.values.flatMapTo(HashSet()) { it.keys }
            .sortedWith(compareByDescending<String> { latest[it] ?: 0 }.thenByDescending { version -> byDay.values.sumOf { it[version] ?: 0 } })
        VMHistoryResponse(
            generatedAt = Instant.now().toString(),
            days = byDay.keys.toList(),
            versions = versions.map { version -> MetricsHistorySeries(version, byDay.values.map { it[version] ?: 0 }) },
        )
    }

    /** Returns the profile id for every entry, aligned to [settings] */
    @OptIn(InternalAPI::class)
    private suspend fun resolveProfiles(scope: Int, settings: List<Map<String, String?>?>): List<Int?> {
        val hashes = settings.map { it?.let { entries -> vmProfileHash(scope, entries) } }
        val missing = HashMap<String, Map<String, String?>>()
        hashes.forEachIndexed { index, hash -> if (hash != null && hash !in profileCache) missing[hash] = settings[index]!! }
        if (missing.isNotEmpty()) {
            selectProfiles(missing.keys)
            val absent = missing.filterKeys { it !in profileCache }
            if (absent.isNotEmpty()) {
                buildStatement("INSERT INTO vm_profile (hash) VALUES (?)").use { statement ->
                    absent.keys.forEach {
                        statement.setBytes(1, hex.parseHex(it))
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                selectProfiles(absent.keys)
                val keys = resolveDict(DICT_KEY, absent.values.flatMapTo(HashSet()) { it.keys })
                buildStatement("INSERT INTO vm_profile_setting (profile_id, key_id, value) VALUES (?, ?, ?)").use { statement ->
                    absent.forEach { (hash, entries) ->
                        val profile = profileCache.getValue(hash)
                        entries.forEach { (key, value) ->
                            statement.setInt(1, profile)
                            statement.setInt(2, keys.getValue(key))
                            if (value == null) statement.setNull(3, Types.VARCHAR) else statement.setString(3, value)
                            statement.addBatch()
                        }
                    }
                    statement.executeBatch()
                }
            }
        }
        return hashes.map { it?.let(profileCache::getValue) }
    }

    @OptIn(InternalAPI::class)
    private suspend fun selectProfiles(hashes: Collection<String>) = hashes.chunked(IN_CHUNK).forEach { chunk ->
        buildStatement("SELECT id, hash FROM vm_profile WHERE hash IN (${chunk.joinToString(",") { "?" }})").use { statement ->
            chunk.forEachIndexed { index, hash -> statement.setBytes(index + 1, hex.parseHex(hash)) }
            statement.executeQuery().use { rs -> while (rs.next()) profileCache[hex.formatHex(rs.getBytes(2))] = rs.getInt(1) }
        }
    }
}
