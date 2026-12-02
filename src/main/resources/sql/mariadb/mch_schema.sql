-- MariaDB schema for anonymous MChallenge usage metrics, same database as every other metrics project (credentials block metrics)
-- One row per install, overwritten on every report. Installs unseen for 30 days are deleted daily.
-- mch_usage and mch_mc_history are kept forever and store strings, because dict ids disappear with their last install.
-- No foreign keys on purpose: they cost an index lookup per write, orphans are collected by SQLChallenge.cleanup()

-- Interned strings, referenced by 3 byte ids
CREATE TABLE IF NOT EXISTS mch_dict (
    id      MEDIUMINT UNSIGNED NOT NULL AUTO_INCREMENT,
    type    TINYINT UNSIGNED   NOT NULL, -- 0 minecraft version, 1 plugin version, 2 platform, 3 challenge key
    value   VARCHAR(64)        NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uq_mch_dict (type, value)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;

CREATE TABLE IF NOT EXISTS mch_server (
    id          BIGINT             NOT NULL, -- random 64 bit install id
    platform    MEDIUMINT UNSIGNED NOT NULL,
    mc_version  MEDIUMINT UNSIGNED NOT NULL,
    version     MEDIUMINT UNSIGNED NOT NULL,
    keyed       BOOLEAN            NOT NULL, -- MUtils account connected
    addons      SMALLINT UNSIGNED  NOT NULL, -- registered addon challenges
    last_seen   DATE               NOT NULL,

    PRIMARY KEY (id),
    INDEX idx_mch_server_last_seen (last_seen)
) ENGINE = InnoDB;

-- Challenges enabled in the GUI, replaced on every report
CREATE TABLE IF NOT EXISTS mch_active (
    server_id   BIGINT             NOT NULL,
    challenge   MEDIUMINT UNSIGNED NOT NULL,

    PRIMARY KEY (server_id, challenge)
) ENGINE = InnoDB;

-- Daily totals per challenge and account state. Usage columns add up every report of that day (each report carries the usage
-- since the install's previous one), active is set by the daily snapshot.
CREATE TABLE IF NOT EXISTS mch_usage (
    day         DATE         NOT NULL,
    challenge   VARCHAR(64)  NOT NULL,
    keyed       BOOLEAN      NOT NULL,
    played      INT UNSIGNED NOT NULL DEFAULT 0, -- reports with any start or play time
    starts      INT UNSIGNED NOT NULL DEFAULT 0,
    minutes     INT UNSIGNED NOT NULL DEFAULT 0,
    active      INT UNSIGNED NOT NULL DEFAULT 0, -- installs with the challenge enabled

    PRIMARY KEY (day, challenge, keyed)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;

-- All time totals per challenge and account state, every report is added on top. Never cleaned up, unaffected by the 30 day install expiry
CREATE TABLE IF NOT EXISTS mch_total (
    challenge   VARCHAR(64)     NOT NULL,
    keyed       BOOLEAN         NOT NULL,
    played      BIGINT UNSIGNED NOT NULL DEFAULT 0, -- reports with any start or play time
    starts      BIGINT UNSIGNED NOT NULL DEFAULT 0,
    minutes     BIGINT UNSIGNED NOT NULL DEFAULT 0,
    first_day   DATE            NOT NULL,

    PRIMARY KEY (challenge, keyed)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;

-- Active installs per Minecraft version and day, written by SQLChallenge.snapshot()
CREATE TABLE IF NOT EXISTS mch_mc_history (
    day         DATE         NOT NULL,
    mc_version  VARCHAR(32)  NOT NULL,
    installs    INT UNSIGNED NOT NULL,

    PRIMARY KEY (day, mc_version)
) ENGINE = InnoDB DEFAULT CHARSET = ascii COLLATE = ascii_bin;
