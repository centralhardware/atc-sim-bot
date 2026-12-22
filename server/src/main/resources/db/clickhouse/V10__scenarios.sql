-- The scenarios. Every load writes all of them as a new revision; readers take the newest revision, in seq order
-- (the order the client lists them in). body is the scenario's JSON (Scenario.kt reads it). The rows come from the
-- data migrations (db/clickhouse/data/).
-- Retry-safe. Needs only CREATE TABLE / INSERT / SELECT.

CREATE TABLE IF NOT EXISTS atc_sim.scenarios
(
    id        LowCardinality(String),
    revision  UInt64, -- load time, unix milliseconds
    seq       UInt16,
    body      String,
    loaded_at DateTime('UTC') DEFAULT now()
)
ENGINE = MergeTree
ORDER BY (revision, seq);
