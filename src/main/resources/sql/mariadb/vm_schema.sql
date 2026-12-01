-- MariaDB schema for anonymous Veinminer usage metrics (database StatsVM)
-- One row per install, overwritten on every report (no history). Installs unseen for 30 days are deleted daily.
-- No foreign keys on purpose: they cost an index lookup per write, orphans are collected by SQLVeinminer.cleanup()

-- Interned strings, referenced by 3 byte ids from every other table
CREATE TABLE IF NOT EXISTS vm_dict (
    id      MEDIUMINT UNSIGNED NOT NULL AUTO_INCREMENT,
    type    TINYINT UNSIGNED   NOT NULL, -- 0 minecraft version, 1 mod version, 2 setting key
    value   VARCHAR(96)        NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uq_vm_dict (type, value)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;

-- Deduplicated settings snapshot, shared by every install with identical settings (MD5 over scope + sorted entries)
CREATE TABLE IF NOT EXISTS vm_profile (
    id      INT UNSIGNED NOT NULL AUTO_INCREMENT,
    hash    BINARY(16)   NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uq_vm_profile_hash (hash)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS vm_profile_setting (
    profile_id  INT UNSIGNED       NOT NULL,
    key_id      MEDIUMINT UNSIGNED NOT NULL,
    value       VARCHAR(32)        NULL, -- NULL = override unset

    PRIMARY KEY (profile_id, key_id)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;

-- Dedicated and integrated (singleplayer) servers, ~40 bytes per row
CREATE TABLE IF NOT EXISTS vm_server (
    id              BIGINT             NOT NULL, -- random 64 bit install id
    platform        TINYINT UNSIGNED   NOT NULL, -- VMPlatform.code
    integrated      BOOLEAN            NOT NULL,
    mc_version      MEDIUMINT UNSIGNED NOT NULL,
    version         MEDIUMINT UNSIGNED NOT NULL,
    enchant_version MEDIUMINT UNSIGNED NULL,
    base_profile    INT UNSIGNED       NOT NULL,
    enchant_profile INT UNSIGNED       NULL,
    group_count     SMALLINT UNSIGNED  NOT NULL,
    last_seen       DATE               NOT NULL,

    PRIMARY KEY (id),
    INDEX idx_vm_server_last_seen (last_seen)
) ENGINE = InnoDB;

-- Clients with the veinminer-client addon, ~22 bytes per row
CREATE TABLE IF NOT EXISTS vm_client (
    id              BIGINT             NOT NULL,
    platform        TINYINT UNSIGNED   NOT NULL,
    mc_version      MEDIUMINT UNSIGNED NOT NULL,
    version         MEDIUMINT UNSIGNED NOT NULL,
    pattern_count   SMALLINT UNSIGNED  NOT NULL,
    whitelist_count SMALLINT UNSIGNED  NOT NULL,
    last_seen       DATE               NOT NULL,

    PRIMARY KEY (id),
    INDEX idx_vm_client_last_seen (last_seen)
) ENGINE = InnoDB;

-- Daily history, kept forever: active installs (servers + clients, seen in the last 30 days) per Minecraft version.
-- One row per day and version (~20 versions -> ~7k rows per year), written by SQLVeinminer.snapshotMcVersions()
CREATE TABLE IF NOT EXISTS vm_mc_history (
    day         DATE         NOT NULL,
    mc_version  VARCHAR(32)  NOT NULL,
    installs    INT UNSIGNED NOT NULL,

    PRIMARY KEY (day, mc_version)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;
