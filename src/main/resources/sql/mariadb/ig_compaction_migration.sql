-- One-time migration for weekly compaction of snapshots older than ~1 month.
-- Apply before deploying the compaction release: read paths depend on `samples`.
ALTER TABLE snapshot_prices ADD COLUMN IF NOT EXISTS samples SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE snapshot_stats  ADD COLUMN IF NOT EXISTS game_listed INT NOT NULL DEFAULT 0;
ALTER TABLE snapshot_stats  ADD COLUMN IF NOT EXISTS samples SMALLINT NOT NULL DEFAULT 1;
