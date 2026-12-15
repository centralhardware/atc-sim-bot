-- The run log (ticks and commands) as rows instead of the cmd_log JSON on the session, plus the session sim
-- version and, for a run continued from a replay, where it came from. Retry-safe throughout.
-- Needs, besides CREATE TABLE / INSERT / SELECT: ALTER ADD COLUMN and ALTER DROP COLUMN on atc_sim.sessions.

ALTER TABLE atc_sim.sessions
    ADD COLUMN IF NOT EXISTS sim_version UInt16 DEFAULT 0, -- SIM_VERSION that recorded it, 0 = before versions
    ADD COLUMN IF NOT EXISTS parent_session_id UUID DEFAULT toUUID('00000000-0000-0000-0000-000000000000'), -- zero = not a fork
    ADD COLUMN IF NOT EXISTS fork_t_ms UInt32 DEFAULT 0; -- sim time in the parent where this run was continued

-- One row per log entry, in order (seq): kind t = n ticks of dt_ms, kind c = a controller command (nlu: what the
-- model read, JSON, empty when the parsers did). The last tick row grows while the run goes on (n only increases), so
-- ReplacingMergeTree(n) keeps its latest upload.
CREATE TABLE IF NOT EXISTS atc_sim.run_log
(
    session_id  UUID,
    seq         UInt32,
    kind        LowCardinality(String),
    dt_ms       UInt32 DEFAULT 0,
    n           UInt32 DEFAULT 0,
    callsign    LowCardinality(String) DEFAULT '',
    text        String DEFAULT '' CODEC(ZSTD(3)),
    nlu         String DEFAULT '' CODEC(ZSTD(3)),
    recorded_at DateTime('UTC') CODEC(Delta, ZSTD(3))
)
ENGINE = ReplacingMergeTree(n)
ORDER BY (session_id, seq)
TTL recorded_at + INTERVAL 90 DAY;

INSERT INTO atc_sim.run_log
(
    session_id,
    seq,
    kind,
    dt_ms,
    n,
    callsign,
    text,
    nlu,
    recorded_at
)
SELECT
    session_id,
    toUInt32(i - 1),
    JSONExtractString(e, 'type'),
    toUInt32(round(JSONExtractFloat(e, 'dt') * 1000)),
    toUInt32(JSONExtractUInt(e, 'n')),
    JSONExtractString(e, 'callsign'),
    JSONExtractString(e, 'text'),
    JSONExtractRaw(e, 'nlu'),
    toDateTime(updated_at)
FROM
(
    SELECT
        session_id,
        updated_at,
        JSONExtractArrayRaw(cmd_log, 'log') AS entries
    FROM atc_sim.sessions FINAL
    WHERE cmd_log != ''
      AND session_id NOT IN (
          SELECT
              session_id
          FROM atc_sim.run_log
      )
)
ARRAY JOIN
    entries AS e,
    arrayEnumerate(entries) AS i;

ALTER TABLE atc_sim.sessions
    DROP COLUMN IF EXISTS cmd_log;
