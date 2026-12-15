-- Session history. Retention: 90 days after the last write.
-- No Nullable columns: an absent value is the column's default ('' / 0 / false).

CREATE TABLE atc_sim.sessions
(
    sid              String,
    session_id       UUID,
    build            LowCardinality(String),
    scenario         LowCardinality(String),
    position         LowCardinality(String),
    timed            Bool DEFAULT false,
    seed             Int64 DEFAULT 0, -- the timetable seed, 0 = none (real seeds are 1..1e9)
    rng_seed         Int64 DEFAULT 0,
    started_at       DateTime64(3, 'UTC'),
    updated_at       DateTime64(3, 'UTC'),
    ended            Bool DEFAULT false,
    end_reason       LowCardinality(String) DEFAULT '',
    duration_s       Float64 DEFAULT 0,
    score            Int32 DEFAULT 0,
    landed           UInt16 DEFAULT 0,
    sep_losses       UInt16 DEFAULT 0,
    go_arounds       UInt16 DEFAULT 0,
    missing_handoffs UInt16 DEFAULT 0,
    grade            LowCardinality(String) DEFAULT '',
    cmd_log          String DEFAULT '' CODEC(ZSTD(3))
)
ENGINE = ReplacingMergeTree(updated_at)
ORDER BY (sid, session_id)
TTL toDateTime(updated_at) + INTERVAL 90 DAY;

CREATE TABLE atc_sim.track
(
    session_id  UUID,
    t           Float32 CODEC(Delta, ZSTD(3)),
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
ORDER BY (session_id, t, callsign)
TTL recorded_at + INTERVAL 90 DAY;

CREATE TABLE atc_sim.events
(
    session_id  UUID,
    t           Float32 CODEC(Delta, ZSTD(3)),
    kind        LowCardinality(String),
    source      LowCardinality(String) DEFAULT '',
    callsigns   Array(LowCardinality(String)),
    delta       Int32 DEFAULT 0,
    reason      LowCardinality(String) DEFAULT '',
    text        String DEFAULT '' CODEC(ZSTD(3)),
    recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3))
)
ENGINE = MergeTree
ORDER BY (session_id, t)
TTL recorded_at + INTERVAL 90 DAY;
