-- One-time migration for weekly compaction and the overview rollup.
-- Apply before deploying: read paths depend on `samples` and `snapshot_rollup`.
-- The rollup is filled by the backend itself on startup (backfillRollup).
ALTER TABLE snapshot_prices ADD COLUMN IF NOT EXISTS samples SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE snapshot_stats  ADD COLUMN IF NOT EXISTS game_listed INT NOT NULL DEFAULT 0;
ALTER TABLE snapshot_stats  ADD COLUMN IF NOT EXISTS samples SMALLINT NOT NULL DEFAULT 1;

CREATE TABLE IF NOT EXISTS snapshot_rollup (
    snapshot_ts         DATETIME(3) NOT NULL,
    type                VARCHAR(64) NOT NULL,
    topseller           BOOLEAN NOT NULL,
    preorder            BOOLEAN NOT NULL,
    giftcard            BOOLEAN NOT NULL,

    game_days           INT NOT NULL,
    sum_discount        DOUBLE NOT NULL,
    sum_abs_discount    DOUBLE NOT NULL,
    min_discount        INT NULL,
    max_discount        INT NOT NULL,
    min_abs_discount    DOUBLE NULL,
    max_abs_discount    DOUBLE NOT NULL,

    PRIMARY KEY (snapshot_ts, type, topseller, preorder, giftcard)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

OPTIMIZE TABLE snapshot_prices;
