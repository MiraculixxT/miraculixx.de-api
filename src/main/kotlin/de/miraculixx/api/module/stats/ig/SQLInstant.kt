package de.miraculixx.api.module.stats.ig

import de.miraculixx.api.data.databaseCredentials
import de.miraculixx.api.json
import de.miraculixx.api.module.stats.DatabaseStructure
import de.miraculixx.api.module.stats.Updater
import io.ktor.utils.io.InternalAPI
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import java.net.URI
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

object SQLInstant : DatabaseStructure(Updater.logger, databaseCredentials.instant_gaming) {
    private val indexesEnsured = AtomicBoolean(false)
    private val categoriesSerializer = ListSerializer(String.serializer())

    private data class RollupKey(val type: String, val topseller: Boolean, val preorder: Boolean, val giftcard: Boolean)
    private const val ROLLUP_UPDATE = """
        game_days = VALUES(game_days),
        sum_discount = VALUES(sum_discount),
        sum_abs_discount = VALUES(sum_abs_discount),
        min_discount = VALUES(min_discount),
        max_discount = VALUES(max_discount),
        min_abs_discount = VALUES(min_abs_discount),
        max_abs_discount = VALUES(max_abs_discount)
    """

    @OptIn(InternalAPI::class)
    suspend fun ensureReadIndexes() {
        if (!indexesEnsured.compareAndSet(false, true)) return

        val indexes = listOf(
            Triple("idx_game_meta_name", "game_meta", "CREATE INDEX idx_game_meta_name ON game_meta(name)"),
            Triple("idx_game_meta_type", "game_meta", "CREATE INDEX idx_game_meta_type ON game_meta(type)"),
            Triple("idx_game_meta_flags", "game_meta", "CREATE INDEX idx_game_meta_flags ON game_meta(preorder, giftcard, topseller, in_stock)"),
            Triple("idx_snapshot_prices_id", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_id ON snapshot_prices(id)"),
            Triple("idx_snapshot_prices_id_ts", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_id_ts ON snapshot_prices(id, snapshot_ts)"),
            Triple("idx_snapshot_prices_ts_discount", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_ts_discount ON snapshot_prices(snapshot_ts, discount)"),
            Triple("idx_snapshot_prices_ts_abs_discount", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_ts_abs_discount ON snapshot_prices(snapshot_ts, abs_discount)"),
            Triple("idx_snapshot_prices_ts_price", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_ts_price ON snapshot_prices(snapshot_ts, price)"),
            Triple("idx_snapshot_prices_ts_retail", "snapshot_prices", "CREATE INDEX idx_snapshot_prices_ts_retail ON snapshot_prices(snapshot_ts, retail)")
        )

        indexes.forEach { (indexName, table, sql) ->
            runCatching {
                if (hasIndex(table, indexName)) return@runCatching
                buildStatement(sql).use { it.execute() }
            }.onFailure { ex ->
                logger.warn("IG index bootstrap statement failed for {}", indexName, ex)
            }
        }
    }

    @OptIn(InternalAPI::class)
    private suspend fun hasIndex(tableName: String, indexName: String): Boolean {
        val sql =
            """
                SELECT 1
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = ?
                  AND index_name = ?
                LIMIT 1
            """.trimIndent()

        return buildStatement(sql).use { statement ->
            statement.setString(1, tableName)
            statement.setString(2, indexName)
            statement.executeQuery().use { it.next() }
        }
    }

    @OptIn(InternalAPI::class)
    suspend fun fetchMeta(): MetaResponse? {
        ensureReadIndexes()

        val types = mutableListOf<String>()
        buildStatement("SELECT DISTINCT type FROM game_meta ORDER BY type").use { statement ->
            statement.executeQuery().use { rs ->
                while (rs.next()) types += rs.getString("type")
            }
        }

        var earliest: Timestamp? = null
        var latest: Timestamp? = null
        buildStatement("SELECT MIN(snapshot_ts) AS earliest, MAX(snapshot_ts) AS latest FROM snapshot_stats").use { statement ->
            statement.executeQuery().use { rs ->
                if (rs.next()) {
                    earliest = rs.getTimestamp("earliest")
                    latest = rs.getTimestamp("latest")
                }
            }
        }

        val earliestTs = earliest ?: return null
        val latestTs = latest ?: return null
        return MetaResponse(
            types = types,
            earliestSnapshotTs = earliestTs.toInstant().toString(),
            latestSnapshotTs = latestTs.toInstant().toString(),
            supportedIntervals = listOf(Interval.Day, Interval.Week, Interval.Month)
        )
    }

    @OptIn(InternalAPI::class)
    suspend fun fetchOverview(request: OverviewRequest): List<OverviewPoint> {
        ensureReadIndexes()

        fun bucket(alias: String) = when (request.interval) {
            Interval.Day -> "CAST(DATE($alias.snapshot_ts) AS CHAR)"
            Interval.Week -> "CAST(YEARWEEK($alias.snapshot_ts, 1) AS CHAR)"
            Interval.Month -> "DATE_FORMAT($alias.snapshot_ts, '%Y-%m')"
        }

        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()

        val zone = ZoneId.systemDefault()
        val fromTs = Timestamp.from(request.from.atStartOfDay(zone).toInstant())
        val toExclusiveTs = Timestamp.from(request.to.plusDays(1).atStartOfDay(zone).toInstant())
        where += "r.snapshot_ts >= ?"
        args += fromTs
        where += "r.snapshot_ts < ?"
        args += toExclusiveTs

        if (!request.type.equals("all", ignoreCase = true)) {
            where += "r.type = ?"
            args += request.type
        }

        if (request.onlyTopseller) {
            where += "r.topseller = true"
        } else {
            if (!request.includePreorder) where += "r.preorder = false"
            if (!request.includeGiftcard) where += "r.giftcard = false"
        }

        // Days per bucket, so compacted weeks and week/month buckets report games per day, not rows
        val daysPerBucket = mutableMapOf<String, Int>()
        buildStatement("SELECT ${bucket("s")} AS bucket, SUM(s.samples) AS days FROM snapshot_stats s WHERE s.snapshot_ts >= ? AND s.snapshot_ts < ? GROUP BY bucket").use { statement ->
            statement.setTimestamp(1, fromTs)
            statement.setTimestamp(2, toExclusiveTs)
            statement.executeQuery().use { rs ->
                while (rs.next()) daysPerBucket[rs.getString("bucket")] = rs.getInt("days")
            }
        }

        val sql =
            """
                SELECT
                    ${bucket("r")} AS bucket,
                    MAX(r.snapshot_ts) AS snapshot_ts,
                    SUM(r.game_days) AS game_days,
                    COALESCE(SUM(r.sum_discount) / NULLIF(SUM(r.game_days), 0), 0) AS avg_discount,
                    COALESCE(MIN(r.min_discount), 0) AS min_discount,
                    COALESCE(MAX(r.max_discount), 0) AS max_discount,
                    COALESCE(SUM(r.sum_abs_discount) / NULLIF(SUM(r.game_days), 0), 0) AS avg_abs_discount,
                    COALESCE(MIN(r.min_abs_discount), 0) AS min_abs_discount,
                    COALESCE(MAX(r.max_abs_discount), 0) AS max_abs_discount
                FROM snapshot_rollup r
                WHERE ${where.joinToString(" AND ")}
                GROUP BY bucket
                ORDER BY snapshot_ts
            """.trimIndent()

        val points = mutableListOf<OverviewPoint>()
        buildStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setAny(index + 1, value) }
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    val days = daysPerBucket[rs.getString("bucket")]?.coerceAtLeast(1) ?: 1
                    points += OverviewPoint(
                        snapshotTs = rs.getTimestamp("snapshot_ts").toInstant().toString(),
                        gameCount = Math.round(rs.getDouble("game_days") / days).toInt(),
                        avgDiscount = rs.getDouble("avg_discount"),
                        minDiscount = rs.getInt("min_discount"),
                        maxDiscount = rs.getInt("max_discount"),
                        avgAbsDiscount = rs.getDouble("avg_abs_discount"),
                        minAbsDiscount = rs.getDouble("min_abs_discount"),
                        maxAbsDiscount = rs.getDouble("max_abs_discount")
                    )
                }
            }
        }
        return points
    }

    @OptIn(InternalAPI::class)
    suspend fun resolveSnapshotTimestamp(raw: String): Timestamp? {
        ensureReadIndexes()

        val date = runCatching { LocalDate.parse(raw) }.getOrNull()
        if (date != null) {
            return latestSnapshotForDate(date)
        }

        val localDateTime = runCatching { LocalDateTime.parse(raw) }.getOrNull()
        if (localDateTime != null) {
            return exactSnapshot(Timestamp.valueOf(localDateTime))
        }

        val instant = runCatching { Instant.parse(raw) }.getOrNull() ?: return null
        val exact = exactSnapshot(Timestamp.from(instant))
        if (exact != null) return exact

        val fallbackDate = instant.atZone(ZoneId.systemDefault()).toLocalDate()
        return latestSnapshotForDate(fallbackDate)
    }

    @OptIn(InternalAPI::class)
    suspend fun fetchGames(request: GamesRequest): Pair<Int, List<GameRow>> {
        ensureReadIndexes()

        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()

        // inStock=true reads the snapshot by primary key; otherwise each game's last price up to the snapshot is resolved once
        val source = if (request.inStock == true) {
            where += "p.snapshot_ts = ?"
            args += request.snapshotTs
            "FROM snapshot_prices p JOIN game_meta m ON m.id = p.id"
        } else {
            args += request.snapshotTs
            if (request.inStock == false) {
                where += "p.snapshot_ts < ?"
                args += request.snapshotTs
            }
            """
                FROM (SELECT id, MAX(snapshot_ts) AS ts FROM snapshot_prices WHERE snapshot_ts <= ? GROUP BY id) last
                JOIN snapshot_prices p ON p.snapshot_ts = last.ts AND p.id = last.id
                JOIN game_meta m ON m.id = last.id
            """.trimIndent()
        }

        if (!request.type.equals("all", ignoreCase = true)) {
            where += "m.type = ?"
            args += request.type
        }
        if (!request.search.isNullOrBlank()) {
            where += "m.name LIKE ?"
            args += "%${request.search}%"
        }
        request.preorder?.let {
            where += "m.preorder = ?"
            args += it
        }
        request.giftcard?.let {
            where += "m.giftcard = ?"
            args += it
        }
        request.topseller?.let {
            where += "m.topseller = ?"
            args += it
        }

        val sortColumn = when (request.sortBy) {
            GameSortField.Discount -> "p.discount"
            GameSortField.AbsDiscount -> "p.abs_discount"
            GameSortField.Price -> "p.price"
            GameSortField.Retail -> "p.retail"
            GameSortField.Name -> "m.name"
        }
        val sortDirection = when (request.sortDir) {
            SortDirection.Asc -> "ASC"
            SortDirection.Desc -> "DESC"
        }
        val offset = (request.page - 1) * request.pageSize

        val whereClause = if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")

        val rowsSql =
            """
                SELECT
                    COUNT(*) OVER () AS total,
                    p.snapshot_ts,
                    m.id,
                    m.name,
                    m.type,
                    m.url,
                    m.categories,
                    m.description,
                    m.topseller,
                    m.preorder,
                    m.giftcard,
                    m.steam_id,
                    p.retail,
                    p.price,
                    p.discount,
                    p.abs_discount
                $source
                $whereClause
                ORDER BY $sortColumn $sortDirection, m.id ASC
                LIMIT ? OFFSET ?
            """.trimIndent()

        val requestedTs = request.snapshotTs
        val rows = mutableListOf<GameRow>()
        var total = 0
        buildStatement(rowsSql).use { statement ->
            var argIndex = 1
            args.forEach { value ->
                statement.setAny(argIndex, value)
                argIndex++
            }
            statement.setInt(argIndex++, request.pageSize)
            statement.setInt(argIndex, offset)

            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    total = rs.getInt("total")
                    val steamIdRaw = rs.getInt("steam_id")
                    val steamId = if (rs.wasNull()) null else steamIdRaw
                    val effectiveTs = rs.getTimestamp("snapshot_ts")
                    rows += GameRow(
                        snapshotTs = effectiveTs.toInstant().toString(),
                        id = rs.getInt("id"),
                        name = rs.getString("name"),
                        type = rs.getString("type"),
                        url = rs.getString("url"),
                        categories = decodeCategories(rs.getString("categories")),
                        description = rs.getString("description"),
                        topseller = rs.getBoolean("topseller"),
                        preorder = rs.getBoolean("preorder"),
                        giftcard = rs.getBoolean("giftcard"),
                        inStock = effectiveTs == requestedTs,
                        steamId = steamId,
                        retail = rs.getDouble("retail"),
                        price = rs.getDouble("price"),
                        discount = rs.getInt("discount"),
                        absDiscount = rs.getDouble("abs_discount")
                    )
                }
            }
        }

        // A page past the end has no row to carry the window count
        if (rows.isEmpty() && request.page > 1) {
            total = buildStatement("SELECT COUNT(*) AS total\n$source\n$whereClause").use { statement ->
                args.forEachIndexed { index, value -> statement.setAny(index + 1, value) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getInt("total") else 0 }
            }
        }
        return total to rows
    }

    @OptIn(InternalAPI::class)
    private suspend fun exactSnapshot(timestamp: Timestamp): Timestamp? {
        val sql = "SELECT snapshot_ts FROM snapshot_stats WHERE snapshot_ts = ? LIMIT 1"
        return buildStatement(sql).use { statement ->
            statement.setTimestamp(1, timestamp)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp("snapshot_ts") else null }
        }
    }

    @OptIn(InternalAPI::class)
    private suspend fun latestSnapshotForDate(date: LocalDate): Timestamp? {
        val zone = ZoneId.systemDefault()
        val start = Timestamp.from(date.atStartOfDay(zone).toInstant())
        val end = Timestamp.from(date.plusDays(1).atStartOfDay(zone).toInstant())
        val sql =
            """
                SELECT snapshot_ts
                FROM snapshot_stats
                WHERE snapshot_ts >= ? AND snapshot_ts < ?
                ORDER BY snapshot_ts DESC
                LIMIT 1
            """.trimIndent()
        val daily = buildStatement(sql).use { statement ->
            statement.setTimestamp(1, start)
            statement.setTimestamp(2, end)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp("snapshot_ts") else null }
        }
        return daily ?: exactSnapshot(Timestamp.from(Availability.weekStart(date).atStartOfDay(zone).toInstant()))
    }

    @OptIn(InternalAPI::class)
    suspend fun fetchGameHistory(request: GameHistoryRequest): GameHistoryData? {
        ensureReadIndexes()

        val where = mutableListOf("p.id = ?")
        val args = mutableListOf<Any>(request.id)

        val zone = ZoneId.systemDefault()
        request.from?.let {
            where += "p.snapshot_ts >= ?"
            args += Timestamp.from(it.atStartOfDay(zone).toInstant())
        }
        request.to?.let {
            where += "p.snapshot_ts < ?"
            args += Timestamp.from(it.plusDays(1).atStartOfDay(zone).toInstant())
        }

        val sql = """
            SELECT p.snapshot_ts, m.name, m.type, m.url, p.retail, p.price, p.discount, p.abs_discount, p.samples
            FROM snapshot_prices p
            JOIN game_meta m ON m.id = p.id
            WHERE ${where.joinToString(" AND ")}
            ORDER BY p.snapshot_ts ASC
        """.trimIndent()

        var name: String? = null
        var type: String? = null
        var url: String? = null
        val points = mutableListOf<GameHistoryPoint>()
        buildStatement(sql).use { statement ->
            args.forEachIndexed { index, value -> statement.setAny(index + 1, value) }
            statement.executeQuery().use { rs ->
                while (rs.next()) {
                    if (name == null) {
                        name = rs.getString("name")
                        type = rs.getString("type")
                        url = rs.getString("url")
                    }
                    points += GameHistoryPoint(
                        snapshotTs = rs.getTimestamp("snapshot_ts").toInstant().toString(),
                        price = rs.getDouble("price"),
                        retail = rs.getDouble("retail"),
                        discount = rs.getInt("discount"),
                        absDiscount = rs.getDouble("abs_discount"),
                        samples = rs.getInt("samples")
                    )
                }
            }
        }
        if (points.isEmpty()) return null

        val snapshots = mutableListOf<Availability.Snapshot>()
        val statsSql = "SELECT snapshot_ts, samples FROM snapshot_stats WHERE snapshot_ts >= ?" + if (request.to != null) " AND snapshot_ts < ?" else ""
        buildStatement("$statsSql ORDER BY snapshot_ts").use { statement ->
            statement.setTimestamp(1, Timestamp.from(Instant.parse(points.first().snapshotTs)))
            request.to?.let { statement.setTimestamp(2, Timestamp.from(it.plusDays(1).atStartOfDay(zone).toInstant())) }
            statement.executeQuery().use { rs ->
                while (rs.next()) snapshots += Availability.Snapshot(rs.getTimestamp("snapshot_ts").toInstant(), rs.getInt("samples"))
            }
        }
        val inStock = points.associate { Instant.parse(it.snapshotTs) to it.samples }
        return GameHistoryData(name = name!!, type = type!!, url = url!!, points = points, availability = Availability.spans(snapshots, inStock))
    }

    /**
     * Builds rollup rows for snapshots that have none yet (initial migration, or a save that predates the table).
     * Uses the current game_meta flags, as the flags at snapshot time are not stored for old snapshots.
     */
    @OptIn(InternalAPI::class)
    suspend fun backfillRollup() {
        val missing = mutableListOf<Timestamp>()
        buildStatement(
            "SELECT s.snapshot_ts FROM snapshot_stats s WHERE NOT EXISTS (SELECT 1 FROM snapshot_rollup r WHERE r.snapshot_ts = s.snapshot_ts) ORDER BY s.snapshot_ts"
        ).use { statement ->
            statement.executeQuery().use { rs -> while (rs.next()) missing += rs.getTimestamp("snapshot_ts") }
        }
        if (missing.isEmpty()) return

        logger.info("IG rollup: backfilling {} snapshots", missing.size)
        var done = 0
        missing.forEach { ts ->
            runCatching {
                buildStatement(
                    """
                        INSERT INTO snapshot_rollup (
                            snapshot_ts, type, topseller, preorder, giftcard, game_days,
                            sum_discount, sum_abs_discount, min_discount, max_discount, min_abs_discount, max_abs_discount
                        )
                        SELECT p.snapshot_ts, m.type, m.topseller, m.preorder, m.giftcard, SUM(p.samples),
                            SUM(p.discount * p.samples), SUM(p.abs_discount * p.samples),
                            MIN(NULLIF(p.discount, 0)), MAX(p.discount), MIN(NULLIF(p.abs_discount, 0)), MAX(p.abs_discount)
                        FROM snapshot_prices p
                        JOIN game_meta m ON m.id = p.id
                        WHERE p.snapshot_ts = ?
                        GROUP BY p.snapshot_ts, m.type, m.topseller, m.preorder, m.giftcard
                        ON DUPLICATE KEY UPDATE $ROLLUP_UPDATE
                    """.trimIndent()
                ).use { statement ->
                    statement.setTimestamp(1, ts)
                    statement.executeUpdate()
                }
                done++
            }.onFailure { logger.error("IG rollup backfill failed for {}", ts, it) }
        }
        IGStatsCache.invalidateAll()
        logger.info("IG rollup: backfilled {}/{} snapshots", done, missing.size)
    }

    @OptIn(InternalAPI::class)
    suspend fun compactOldSnapshots(keepDailyDays: Long = 30) {
        backfillRollup()
        val zone = ZoneId.systemDefault()
        val cutoff = Availability.weekStart(LocalDate.now(zone).minusDays(keepDailyDays))
        val snapshots = mutableListOf<LocalDateTime>()
        buildStatement("SELECT snapshot_ts FROM snapshot_stats WHERE snapshot_ts < ? ORDER BY snapshot_ts").use { statement ->
            statement.setTimestamp(1, Timestamp.valueOf(cutoff.atStartOfDay()))
            statement.executeQuery().use { rs ->
                while (rs.next()) snapshots += rs.getTimestamp("snapshot_ts").toLocalDateTime()
            }
        }

        val weeks = Availability.weeksToCompact(snapshots)
        if (weeks.isEmpty()) return logger.info("IG compaction: nothing to compact before {}", cutoff)
        var compacted = 0
        weeks.forEach { week -> if (compactWeek(week)) compacted++ }
        IGStatsCache.invalidateAll()
        logger.info("IG compaction: merged {}/{} weeks before {} into weekly rows", compacted, weeks.size, cutoff)
    }

    @OptIn(InternalAPI::class)
    private suspend fun compactWeek(week: LocalDate): Boolean {
        val start = Timestamp.valueOf(week.atStartOfDay())
        val end = Timestamp.valueOf(week.plusWeeks(1).atStartOfDay())
        fun PreparedStatement.bindWeek(withTarget: Boolean) = apply {
            var i = 1
            if (withTarget) setTimestamp(i++, start)
            setTimestamp(i++, start)
            setTimestamp(i, end)
        }

        buildStatement("START TRANSACTION").use { it.execute() }
        return try {
            // Sources include an existing Monday row, so weighting by samples keeps re-runs exact
            buildStatement(
                """
                    INSERT INTO snapshot_prices (snapshot_ts, id, price, retail, discount, samples)
                    SELECT ?, id,
                        ROUND(SUM(price * samples) / SUM(samples), 2),
                        ROUND(SUM(retail * samples) / SUM(samples), 2),
                        ROUND(SUM(discount * samples) / SUM(samples)),
                        SUM(samples)
                    FROM snapshot_prices
                    WHERE snapshot_ts >= ? AND snapshot_ts < ?
                    GROUP BY id
                    ON DUPLICATE KEY UPDATE
                        price = VALUES(price),
                        retail = VALUES(retail),
                        discount = VALUES(discount),
                        samples = VALUES(samples)
                """.trimIndent()
            ).use { it.bindWeek(true).executeUpdate() }

            buildStatement(
                """
                    INSERT INTO snapshot_stats (
                        snapshot_ts, game_count, game_listed,
                        avg_discount, min_discount, max_discount,
                        avg_abs_discount, min_abs_discount, max_abs_discount, samples
                    )
                    SELECT ?,
                        ROUND(SUM(game_count * samples) / SUM(samples)),
                        ROUND(SUM(game_listed * samples) / SUM(samples)),
                        COALESCE(SUM(avg_discount * game_count * samples) / NULLIF(SUM(game_count * samples), 0), 0),
                        COALESCE(MIN(NULLIF(min_discount, 0)), 0),
                        MAX(max_discount),
                        COALESCE(SUM(avg_abs_discount * game_count * samples) / NULLIF(SUM(game_count * samples), 0), 0),
                        COALESCE(MIN(NULLIF(min_abs_discount, 0)), 0),
                        MAX(max_abs_discount),
                        SUM(samples)
                    FROM snapshot_stats
                    WHERE snapshot_ts >= ? AND snapshot_ts < ?
                    ON DUPLICATE KEY UPDATE
                        game_count = VALUES(game_count),
                        game_listed = VALUES(game_listed),
                        avg_discount = VALUES(avg_discount),
                        min_discount = VALUES(min_discount),
                        max_discount = VALUES(max_discount),
                        avg_abs_discount = VALUES(avg_abs_discount),
                        min_abs_discount = VALUES(min_abs_discount),
                        max_abs_discount = VALUES(max_abs_discount),
                        samples = VALUES(samples)
                """.trimIndent()
            ).use { it.bindWeek(true).executeUpdate() }

            buildStatement(
                """
                    INSERT INTO snapshot_rollup (
                        snapshot_ts, type, topseller, preorder, giftcard, game_days,
                        sum_discount, sum_abs_discount, min_discount, max_discount, min_abs_discount, max_abs_discount
                    )
                    SELECT ?, type, topseller, preorder, giftcard, SUM(game_days),
                        SUM(sum_discount), SUM(sum_abs_discount), MIN(min_discount), MAX(max_discount), MIN(min_abs_discount), MAX(max_abs_discount)
                    FROM snapshot_rollup
                    WHERE snapshot_ts >= ? AND snapshot_ts < ?
                    GROUP BY type, topseller, preorder, giftcard
                    ON DUPLICATE KEY UPDATE $ROLLUP_UPDATE
                """.trimIndent()
            ).use { it.bindWeek(true).executeUpdate() }

            val deleted = buildStatement("DELETE FROM snapshot_prices WHERE snapshot_ts > ? AND snapshot_ts < ?").use { it.bindWeek(false).executeUpdate() }
            buildStatement("DELETE FROM snapshot_stats WHERE snapshot_ts > ? AND snapshot_ts < ?").use { it.bindWeek(false).executeUpdate() }
            buildStatement("DELETE FROM snapshot_rollup WHERE snapshot_ts > ? AND snapshot_ts < ?").use { it.bindWeek(false).executeUpdate() }
            buildStatement("COMMIT").use { it.execute() }
            logger.info("IG compaction: week {} merged, {} daily price rows removed", week, deleted)
            true
        } catch (exception: Exception) {
            runCatching { buildStatement("ROLLBACK").use { it.execute() } }
            logger.error("IG compaction failed for week {}", week, exception)
            false
        }
    }

    private fun PreparedStatement.setAny(index: Int, value: Any) {
        when (value) {
            is Timestamp -> setTimestamp(index, value)
            is String -> setString(index, value)
            is Int -> setInt(index, value)
            is Boolean -> setBoolean(index, value)
            is Double -> setDouble(index, value)
            is Long -> setLong(index, value)
            else -> setObject(index, value)
        }
    }

    private fun decodeCategories(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(categoriesSerializer, raw) }.getOrDefault(emptyList())
    }

    private fun isGiftcard(hit: IGHitResponse): Boolean {
        val type = hit.type.lowercase()
        return type.contains("giftcard") || type.contains("gift card") || type == "gift"
    }

    @OptIn(InternalAPI::class)
    suspend fun saveSnapshot(games: List<IGHitResponse>) {
        if (games.isEmpty()) {
            logger.warn("IG snapshot skipped: no games available")
            return
        }

        val gamesInStock = games.filter { it.stock }
        val snapshotTimestamp = Timestamp(System.currentTimeMillis())
        val nonZeroDiscounts = gamesInStock.map { it.discount }.filter { it > 0 }
        val nonZeroAbsoluteDiscounts = gamesInStock.map { it.retail - it.price }.filter { it > 0.0 }

        val gamesListed = games.size
        val gameCount = gamesInStock.size
        val avgDiscount = gamesInStock.map { it.discount.toDouble() }.average().takeIf { !it.isNaN() } ?: 0.0
        val minDiscount = nonZeroDiscounts.minOrNull() ?: 0
        val maxDiscount = nonZeroDiscounts.maxOrNull() ?: 0
        val avgAbsDiscount = gamesInStock.map { it.retail - it.price }.average().takeIf { !it.isNaN() } ?: 0.0
        val minAbsDiscount = nonZeroAbsoluteDiscounts.minOrNull() ?: 0.0
        val maxAbsDiscount = nonZeroAbsoluteDiscounts.maxOrNull() ?: 0.0

        buildStatement("START TRANSACTION").use { it.execute() }
        try {
            buildStatement(
                """
                    INSERT INTO game_meta (
                        id, name, type, url, categories, description,
                        topseller, preorder, giftcard, in_stock, steam_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        name = VALUES(name),
                        type = VALUES(type),
                        url = VALUES(url),
                        categories = VALUES(categories),
                        description = VALUES(description),
                        topseller = VALUES(topseller),
                        preorder = VALUES(preorder),
                        giftcard = VALUES(giftcard),
                        in_stock = VALUES(in_stock),
                        steam_id = VALUES(steam_id)
                """.trimIndent()
            ).use { statement ->
                games.forEach { game ->
                    statement.setInt(1, game.id)
                    statement.setString(2, game.name)
                    statement.setString(3, game.type)
                    statement.setString(4, extractSeoSlug(game.url) ?: "undefined")
                    statement.setString(5, json.encodeToString(game.category))
                    statement.setString(6, game.short_description)
                    statement.setBoolean(7, game.topseller)
                    statement.setBoolean(8, game.preorder)
                    statement.setBoolean(9, isGiftcard(game))
                    statement.setBoolean(10, game.stock)
                    if (game.steam_id > 0) statement.setInt(11, game.steam_id)
                    else statement.setNull(11, Types.INTEGER)
                    statement.addBatch()
                }
                statement.executeBatch()
            }

            buildStatement(
                """
                    INSERT INTO snapshot_prices (
                        snapshot_ts, id, price, retail, discount
                    ) VALUES (?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        price = VALUES(price),
                        retail = VALUES(retail),
                        discount = VALUES(discount)
                """.trimIndent()
            ).use { statement ->
                gamesInStock.forEach { game ->
                    statement.setTimestamp(1, snapshotTimestamp)
                    statement.setInt(2, game.id)
                    statement.setDouble(3, game.price)
                    statement.setDouble(4, if (game.retail > 0) game.retail else game.price)
                    statement.setInt(5, game.discount)
                    statement.addBatch()
                }
                statement.executeBatch()
            }

            buildStatement(
                """
                    INSERT INTO snapshot_stats (
                        snapshot_ts,
                        game_count, game_listed,
                        avg_discount, min_discount, max_discount,
                        avg_abs_discount, min_abs_discount, max_abs_discount
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        game_count = VALUES(game_count),
                        game_listed = VALUES(game_listed),
                        avg_discount = VALUES(avg_discount),
                        min_discount = VALUES(min_discount),
                        max_discount = VALUES(max_discount),
                        avg_abs_discount = VALUES(avg_abs_discount),
                        min_abs_discount = VALUES(min_abs_discount),
                        max_abs_discount = VALUES(max_abs_discount)
                """.trimIndent()
            ).use { statement ->
                statement.setTimestamp(1, snapshotTimestamp)
                statement.setInt(2, gameCount)
                statement.setInt(3, gamesListed)
                statement.setDouble(4, avgDiscount)
                statement.setInt(5, minDiscount)
                statement.setInt(6, maxDiscount)
                statement.setDouble(7, avgAbsDiscount)
                statement.setDouble(8, minAbsDiscount)
                statement.setDouble(9, maxAbsDiscount)
                statement.executeUpdate()
            }

            // Not fatal: a missing rollup is rebuilt by backfillRollup, a lost snapshot is not
            runCatching { buildStatement(
                """
                    INSERT INTO snapshot_rollup (
                        snapshot_ts, type, topseller, preorder, giftcard, game_days,
                        sum_discount, sum_abs_discount, min_discount, max_discount, min_abs_discount, max_abs_discount
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE $ROLLUP_UPDATE
                """.trimIndent()
            ).use { statement ->
                gamesInStock.groupBy { RollupKey(it.type, it.topseller, it.preorder, isGiftcard(it)) }.forEach { (key, group) ->
                    val discounts = group.map { it.discount }
                    val savings = group.map { (if (it.retail > 0) it.retail else it.price) - it.price }
                    statement.setTimestamp(1, snapshotTimestamp)
                    statement.setString(2, key.type)
                    statement.setBoolean(3, key.topseller)
                    statement.setBoolean(4, key.preorder)
                    statement.setBoolean(5, key.giftcard)
                    statement.setInt(6, group.size)
                    statement.setDouble(7, discounts.sum().toDouble())
                    statement.setDouble(8, savings.sum())
                    discounts.filter { it > 0 }.minOrNull()?.let { statement.setInt(9, it) } ?: statement.setNull(9, Types.INTEGER)
                    statement.setInt(10, discounts.max())
                    savings.filter { it > 0.0 }.minOrNull()?.let { statement.setDouble(11, it) } ?: statement.setNull(11, Types.DOUBLE)
                    statement.setDouble(12, savings.max())
                    statement.addBatch()
                }
                statement.executeBatch()
            } }.onFailure { logger.warn("IG rollup write failed for {}, backfill will retry", snapshotTimestamp, it) }

            buildStatement("COMMIT").use { it.execute() }
            IGStatsCache.invalidateAll()
            logger.info("IG snapshot persisted for {} games at {}", gameCount, snapshotTimestamp)
        } catch (exception: Exception) {
            runCatching { buildStatement("ROLLBACK").use { it.execute() } }
            logger.error("IG snapshot save failed", exception)
        }
    }

    private fun extractSeoSlug(url: String): String? {
        val path = runCatching { URI(url).path }.getOrNull() ?: return null
        val segment = path
            .trim('/')
            .split('/')
            .firstOrNull { it.contains("-buy-") }
            ?: return null
        return segment.substringAfter("-buy-", missingDelimiterValue = "").takeIf { it.isNotBlank() }
    }
}