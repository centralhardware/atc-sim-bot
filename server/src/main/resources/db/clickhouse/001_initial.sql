-- 001: the history schema as first deployed (IF NOT EXISTS: the tables predate migrations in production).
CREATE TABLE IF NOT EXISTS atc_sim.sessions (sid String, session_id UUID, build LowCardinality(String), scenario LowCardinality(String),
    position LowCardinality(String), timed Bool, seed Nullable(Int64), rng_seed Int64, started_at DateTime64(3, 'UTC'),
    updated_at DateTime64(3, 'UTC'), ended Bool, end_reason String, duration_s Float64, score Int32, landed UInt16,
    sep_losses UInt16, go_arounds UInt16, missing_handoffs UInt16, grade LowCardinality(String), cmd_log String CODEC(ZSTD(3)))
    ENGINE = ReplacingMergeTree(updated_at) ORDER BY (sid, session_id) TTL toDateTime(updated_at) + INTERVAL 90 DAY;

CREATE TABLE IF NOT EXISTS atc_sim.track (session_id UUID, t Float32 CODEC(Delta, ZSTD(3)), callsign LowCardinality(String),
    type LowCardinality(String), x Float32 CODEC(ZSTD(3)), y Float32 CODEC(ZSTD(3)), alt Int32 CODEC(Delta, ZSTD(3)),
    hdg UInt16 CODEC(ZSTD(3)), gs UInt16 CODEC(ZSTD(3)), vs Int16 CODEC(ZSTD(3)), cmd_alt Int32 CODEC(ZSTD(3)),
    cmd_hdg UInt16 CODEC(ZSTD(3)), cmd_ias UInt16 CODEC(ZSTD(3)), phase LowCardinality(String), label LowCardinality(String),
    rwy LowCardinality(String), route LowCardinality(String), ai Bool, departure Bool, emergency LowCardinality(String),
    recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3)))
    ENGINE = MergeTree ORDER BY (session_id, t, callsign) TTL recorded_at + INTERVAL 90 DAY;

CREATE TABLE IF NOT EXISTS atc_sim.events (session_id UUID, t Float32 CODEC(Delta, ZSTD(3)), kind LowCardinality(String),
    source LowCardinality(String), callsigns Array(LowCardinality(String)), delta Int32, reason LowCardinality(String),
    text String CODEC(ZSTD(3)), recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3)))
    ENGINE = MergeTree ORDER BY (session_id, t) TTL recorded_at + INTERVAL 90 DAY;
