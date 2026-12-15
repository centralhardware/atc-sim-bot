-- Sim time as whole milliseconds (UInt32) instead of Float32: lossless, and Delta works on exact steps.
-- t is in the sorting key, so the type cannot be altered in place: new tables, copy, drop the old ones.
-- Retry-safe: CREATE IF NOT EXISTS, and a copy skips sessions already copied.
-- Needs, besides CREATE TABLE / INSERT / SELECT: DROP TABLE on atc_sim.track and atc_sim.events.

CREATE TABLE IF NOT EXISTS atc_sim.track_points
(
    session_id  UUID,
    t_ms        UInt32 CODEC(Delta, ZSTD(3)), -- sim time in milliseconds
    callsign    LowCardinality(String),
    type        LowCardinality(String) DEFAULT '',
    x           Float32 CODEC(ZSTD(3)),
    y           Float32 CODEC(ZSTD(3)),
    alt         Int32 CODEC(Delta, ZSTD(3)),
    hdg         UInt16 CODEC(ZSTD(3)),
    gs          UInt16 CODEC(ZSTD(3)),
    vs          Int16 CODEC(ZSTD(3)),
    cmd_alt     Int32 DEFAULT 0 CODEC(ZSTD(3)),
    cmd_hdg     UInt16 DEFAULT 0 CODEC(ZSTD(3)),
    cmd_ias     UInt16 DEFAULT 0 CODEC(ZSTD(3)),
    phase       LowCardinality(String) DEFAULT '',
    label       LowCardinality(String) DEFAULT '',
    rwy         LowCardinality(String) DEFAULT '',
    route       LowCardinality(String) DEFAULT '',
    ai          Bool DEFAULT false,
    departure   Bool DEFAULT false,
    emergency   LowCardinality(String) DEFAULT '',
    recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3))
)
ENGINE = MergeTree
ORDER BY (session_id, t_ms, callsign)
TTL recorded_at + INTERVAL 90 DAY;

CREATE TABLE IF NOT EXISTS atc_sim.session_events
(
    session_id  UUID,
    t_ms        UInt32 CODEC(Delta, ZSTD(3)), -- sim time in milliseconds
    kind        LowCardinality(String),
    source      LowCardinality(String) DEFAULT '',
    callsigns   Array(LowCardinality(String)),
    delta       Int32 DEFAULT 0,
    reason      LowCardinality(String) DEFAULT '',
    text        String DEFAULT '' CODEC(ZSTD(3)),
    recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3))
)
ENGINE = MergeTree
ORDER BY (session_id, t_ms)
TTL recorded_at + INTERVAL 90 DAY;

INSERT INTO atc_sim.track_points
(
    session_id,
    t_ms,
    callsign,
    type,
    x,
    y,
    alt,
    hdg,
    gs,
    vs,
    cmd_alt,
    cmd_hdg,
    cmd_ias,
    phase,
    label,
    rwy,
    route,
    ai,
    departure,
    emergency,
    recorded_at
)
SELECT
    session_id,
    toUInt32(round(t * 1000)),
    callsign,
    type,
    x,
    y,
    alt,
    hdg,
    gs,
    vs,
    cmd_alt,
    cmd_hdg,
    cmd_ias,
    phase,
    label,
    rwy,
    route,
    ai,
    departure,
    emergency,
    recorded_at
FROM atc_sim.track
WHERE session_id NOT IN (
    SELECT
        session_id
    FROM atc_sim.track_points
);

INSERT INTO atc_sim.session_events
(
    session_id,
    t_ms,
    kind,
    source,
    callsigns,
    delta,
    reason,
    text,
    recorded_at
)
SELECT
    session_id,
    toUInt32(round(t * 1000)),
    kind,
    source,
    callsigns,
    delta,
    reason,
    text,
    recorded_at
FROM atc_sim.events
WHERE session_id NOT IN (
    SELECT
        session_id
    FROM atc_sim.session_events
);

DROP TABLE IF EXISTS atc_sim.track;

DROP TABLE IF EXISTS atc_sim.events;
