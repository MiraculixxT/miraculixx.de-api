package de.miraculixx.api.module.stats.mch

import de.miraculixx.api.module.stats.metrics.MetricsDatabase
import de.miraculixx.api.module.stats.metrics.MetricsHistorySeries
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.sync.withLock
import java.time.Instant

object SQLChallenge : MetricsDatabase("mch", 4) {
    private const val DICT_MC = 0
    private const val DICT_VERSION = 1
    private const val DICT_PLATFORM = 2
    private const val DICT_CHALLENGE = 3
    const val USAGE_DAYS = 30

    @OptIn(InternalAPI::class)
    suspend fun saveServers(rows: List<MCHServerRow>) = transaction("servers", rows.size) {
        val mc = resolveDict(DICT_MC, rows.map { it.mcVersion })
        val versions = resolveDict(DICT_VERSION, rows.map { it.version })
        val platforms = resolveDict(DICT_PLATFORM, rows.map { it.platform })
        val challenges = resolveDict(DICT_CHALLENGE, rows.flatMapTo(HashSet()) { it.active })
        buildStatement(
            """
                INSERT INTO mch_server (id, platform, mc_version, version, keyed, addons, last_seen)
                VALUES (?, ?, ?, ?, ?, ?, CURDATE())
                ON DUPLICATE KEY UPDATE
                    platform = VALUES(platform),
                    mc_version = VALUES(mc_version),
                    version = VALUES(version),
                    keyed = VALUES(keyed),
                    addons = VALUES(addons),
                    last_seen = VALUES(last_seen)
            """.trimIndent()
        ).use { statement ->
            rows.forEach { row ->
                statement.setLong(1, row.id)
                statement.setInt(2, platforms.getValue(row.platform))
                statement.setInt(3, mc.getValue(row.mcVersion))
                statement.setInt(4, versions.getValue(row.version))
                statement.setBoolean(5, row.keyed)
                statement.setInt(6, row.addons)
                statement.addBatch()
            }
            statement.executeBatch()
        }

        rows.chunked(IN_CHUNK).forEach { chunk ->
            buildStatement("DELETE FROM mch_active WHERE server_id IN (${chunk.joinToString(",") { "?" }})").use { statement ->
                chunk.forEachIndexed { index, row -> statement.setLong(index + 1, row.id) }
                statement.executeUpdate()
            }
        }
        if (rows.any { it.active.isNotEmpty() }) buildStatement("INSERT INTO mch_active (server_id, challenge) VALUES (?, ?)").use { statement ->
            rows.forEach { row ->
                row.active.forEach {
                    statement.setLong(1, row.id)
                    statement.setInt(2, challenges.getValue(it))
                    statement.addBatch()
                }
            }
            statement.executeBatch()
        }

        // played, starts, minutes per challenge and account state, added onto today's totals
        val usage = HashMap<Pair<String, Boolean>, LongArray>()
        rows.forEach { row ->
            row.usage.forEach { (key, delta) ->
                val totals = usage.getOrPut(key to row.keyed) { LongArray(3) }
                totals[0]++
                totals[1] += delta.starts.toLong()
                totals[2] += delta.minutes.toLong()
            }
        }
        if (usage.isEmpty()) return@transaction
        val add = "played = played + VALUES(played), starts = starts + VALUES(starts), minutes = minutes + VALUES(minutes)"
        listOf(
            "INSERT INTO mch_usage (day, challenge, keyed, played, starts, minutes) VALUES (CURDATE(), ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE $add",
            "INSERT INTO mch_total (challenge, keyed, played, starts, minutes, first_day) VALUES (?, ?, ?, ?, ?, CURDATE()) ON DUPLICATE KEY UPDATE $add",
        ).forEach { sql -> buildStatement(sql).use { statement ->
            usage.forEach { (key, totals) ->
                statement.setString(1, key.first)
                statement.setBoolean(2, key.second)
                statement.setLong(3, totals[0])
                statement.setLong(4, totals[1])
                statement.setLong(5, totals[2])
                statement.addBatch()
            }
            statement.executeBatch()
        } }
    }

    /** Streams every install once and aggregates in memory, usage comes from the last [USAGE_DAYS] days of mch_usage */
    suspend fun fetchStats(): MCHStatsResponse = lock.withLock {
        val names = dictNames()
        val name = { id: Int -> names[id] ?: "unknown" }

        var total = 0
        var keyed = 0
        var withAddons = 0
        val platforms = HashMap<Int, Int>()
        val mcVersions = HashMap<Int, Int>()
        val versions = HashMap<Int, Int>()
        val addons = RangeAccumulator()
        query("SELECT platform, mc_version, version, keyed, addons FROM mch_server") { rs ->
            total++
            platforms.increment(rs.getInt(1))
            mcVersions.increment(rs.getInt(2))
            versions.increment(rs.getInt(3))
            if (rs.getBoolean(4)) keyed++
            val count = rs.getInt(5)
            if (count > 0) withAddons++
            addons.add(count)
        }

        // key -> [free, keyed] -> active, played, starts, minutes
        val challenges = HashMap<String, Array<LongArray>>()
        fun slot(key: String, keyed: Boolean) = challenges.getOrPut(key) { Array(2) { LongArray(4) } }[if (keyed) 1 else 0]
        query("SELECT a.challenge, s.keyed, COUNT(*) FROM mch_active a JOIN mch_server s ON s.id = a.server_id GROUP BY a.challenge, s.keyed") { rs ->
            slot(names[rs.getInt(1)] ?: return@query, rs.getBoolean(2))[0] = rs.getLong(3)
        }
        query(
            """
                SELECT challenge, keyed, SUM(played), SUM(starts), SUM(minutes) FROM mch_usage
                WHERE day > CURDATE() - INTERVAL $USAGE_DAYS DAY GROUP BY challenge, keyed
            """.trimIndent()
        ) { rs ->
            val totals = slot(rs.getString(1), rs.getBoolean(2))
            totals[1] = rs.getLong(3)
            totals[2] = rs.getLong(4)
            totals[3] = rs.getLong(5)
        }
        // key -> played, starts, minutes, keyed and free combined, plus the first day
        val allTime = HashMap<String, Pair<LongArray, String>>()
        query("SELECT challenge, SUM(played), SUM(starts), SUM(minutes), MIN(first_day) FROM mch_total GROUP BY challenge") { rs ->
            allTime[rs.getString(1)] = longArrayOf(rs.getLong(2), rs.getLong(3), rs.getLong(4)) to rs.getDate(5).toLocalDate().toString()
            slot(rs.getString(1), false)
        }
        fun LongArray.usage() = MCHUsage(get(0).toInt(), get(1).toInt(), get(2), get(3))
        fun total(key: String) = allTime[key]?.let { (totals, since) -> MCHTotal(totals[0], totals[1], totals[2], since) }

        MCHStatsResponse(
            generatedAt = Instant.now().toString(),
            usageDays = USAGE_DAYS,
            servers = MCHServerStats(
                total = total,
                keyed = keyed,
                platforms = platforms.named(name),
                mcVersions = mcVersions.named(name),
                versions = versions.named(name),
                addons = addons.result(),
                withAddons = withAddons,
            ),
            challenges = challenges.map { (key, slots) -> MCHChallengeStats(key, slots[1].usage(), slots[0].usage(), total(key)) }
                .sortedWith(compareByDescending<MCHChallengeStats> { it.keyed.active + it.free.active }.thenByDescending { it.keyed.starts + it.free.starts }),
        )
    }

    /** Deletes installs unseen for [keepDays] days, then their enabled challenges and every dictionary entry nothing references anymore */
    suspend fun cleanup(keepDays: Int = 30) = lock.withLock {
        try {
            val installs = deleteChunked("DELETE FROM mch_server WHERE last_seen < CURDATE() - INTERVAL $keepDays DAY LIMIT $DELETE_CHUNK")
            update("DELETE a FROM mch_active a LEFT JOIN mch_server s ON s.id = a.server_id WHERE s.id IS NULL")
            val entries = update(
                """
                    DELETE d FROM mch_dict d
                    LEFT JOIN (
                        SELECT platform AS id FROM mch_server
                        UNION SELECT mc_version FROM mch_server
                        UNION SELECT version FROM mch_server
                        UNION SELECT challenge FROM mch_active
                    ) used ON used.id = d.id
                    WHERE used.id IS NULL
                """.trimIndent()
            )
            logger.info("MCH cleanup removed {} installs, {} dictionary entries", installs, entries)
        } catch (exception: Exception) {
            logger.error("MCH cleanup failed", exception)
        }
        clearCaches()
    }

    /**
     * Stores the active installs per Minecraft version and the enabled challenges for the day [daysAgo] days back, run after [cleanup].
     * Idempotent, a rerun replaces that day's values. Returns the number of Minecraft versions written, null on failure.
     */
    suspend fun snapshot(daysAgo: Int = 1): Int? = lock.withLock {
        val day = "CURDATE() - INTERVAL $daysAgo DAY"
        lockedTransaction("history snapshot") {
            update("DELETE FROM mch_mc_history WHERE day = $day")
            val versions = update(
                """
                    INSERT INTO mch_mc_history (day, mc_version, installs)
                    SELECT $day, d.value, COUNT(*) FROM mch_server s JOIN mch_dict d ON d.id = s.mc_version
                    GROUP BY d.value
                """.trimIndent()
            )
            update("UPDATE mch_usage SET active = 0 WHERE day = $day")
            update(
                """
                    INSERT INTO mch_usage (day, challenge, keyed, active)
                    SELECT $day, d.value, s.keyed, COUNT(*) FROM mch_active a
                    JOIN mch_server s ON s.id = a.server_id
                    JOIN mch_dict d ON d.id = a.challenge
                    GROUP BY d.value, s.keyed
                    ON DUPLICATE KEY UPDATE active = VALUES(active)
                """.trimIndent()
            )
            versions
        }?.also { logger.info("MCH history updated ({} Minecraft versions, {} days ago)", it, daysAgo) }
    }

    /** Only days with a snapshot are listed so gaps never read as drops, usage of other days is left out */
    @OptIn(InternalAPI::class)
    suspend fun fetchHistory(days: Int): MCHHistoryResponse = lock.withLock {
        val byDay = sortedMapOf<String, HashMap<String, Int>>()
        buildStatement("SELECT day, mc_version, installs FROM mch_mc_history WHERE day >= CURDATE() - INTERVAL ? DAY").use { statement ->
            statement.setInt(1, days)
            statement.executeQuery().use { rs -> while (rs.next()) byDay.getOrPut(rs.getDate(1).toLocalDate().toString()) { HashMap() }[rs.getString(2)] = rs.getInt(3) }
        }
        val dayIndex = byDay.keys.withIndex().associate { it.value to it.index }

        // key -> active, played, starts, minutes per day
        val usage = HashMap<String, Array<LongArray>>()
        buildStatement(
            """
                SELECT day, challenge, SUM(active), SUM(played), SUM(starts), SUM(minutes) FROM mch_usage
                WHERE day >= CURDATE() - INTERVAL ? DAY GROUP BY day, challenge
            """.trimIndent()
        ).use { statement ->
            statement.setInt(1, days)
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    val index = dayIndex[rs.getDate(1).toLocalDate().toString()] ?: continue
                    val series = usage.getOrPut(rs.getString(2)) { Array(4) { LongArray(dayIndex.size) } }
                    for (column in 0..3) series[column][index] = rs.getLong(column + 3)
                }
            }
        }

        val latest = byDay.values.lastOrNull().orEmpty()
        val versions = byDay.values.flatMapTo(HashSet()) { it.keys }
            .sortedWith(compareByDescending<String> { latest[it] ?: 0 }.thenByDescending { version -> byDay.values.sumOf { it[version] ?: 0 } })
        MCHHistoryResponse(
            generatedAt = Instant.now().toString(),
            days = byDay.keys.toList(),
            versions = versions.map { version -> MetricsHistorySeries(version, byDay.values.map { it[version] ?: 0 }) },
            challenges = usage.map { (key, series) ->
                MCHChallengeSeries(key, series[0].map(Long::toInt), series[1].map(Long::toInt), series[2].toList(), series[3].toList())
            }.sortedWith(compareByDescending<MCHChallengeSeries> { it.active.lastOrNull() ?: 0 }.thenByDescending { it.starts.sum() }),
        )
    }
}
