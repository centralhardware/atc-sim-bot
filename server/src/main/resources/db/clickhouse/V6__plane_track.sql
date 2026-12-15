-- The track ordered per plane (session_id, callsign, t_ms): each column then holds the smooth series of one plane, which
-- the codecs compress far better than the time-ordered mix of planes (TrackCodecBenchmark, 4 sessions, 34694 rows:
-- 132 KB against 346 KB for the measured columns, x and y Delta 54 KB each against 125 KB).
-- Retry-safe: CREATE IF NOT EXISTS, and the copy skips rows already copied (by session, callsign and time).
-- Needs, besides CREATE TABLE / INSERT / SELECT: DROP TABLE on atc_sim.track_points.

CREATE TABLE IF NOT EXISTS atc_sim.plane_track
(
    session_id  UUID,
    callsign    LowCardinality(String),
    t_ms        UInt32 CODEC(DoubleDelta, ZSTD(3)), -- sim time in milliseconds
    type        LowCardinality(String) DEFAULT '',
    x           Float32 CODEC(Delta, ZSTD(3)),
    y           Float32 CODEC(Delta, ZSTD(3)),
    alt         Int32 CODEC(Delta, ZSTD(3)),
    hdg         UInt16 CODEC(Delta, ZSTD(3)),
    gs          UInt16 CODEC(Delta, ZSTD(3)),
    vs          Int16 CODEC(Delta, ZSTD(3)),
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
    recorded_at DateTime('UTC') CODEC(DoubleDelta, ZSTD(3))
)
ENGINE = MergeTree
ORDER BY (session_id, callsign, t_ms)
TTL recorded_at + INTERVAL 90 DAY;

INSERT INTO atc_sim.plane_track
(
    session_id,
    callsign,
    t_ms,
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
    callsign,
    t_ms,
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
FROM atc_sim.track_points
WHERE (session_id, callsign, t_ms) NOT IN (
    SELECT
        session_id,
        callsign,
        t_ms
    FROM atc_sim.plane_track
);

DROP TABLE IF EXISTS atc_sim.track_points;
