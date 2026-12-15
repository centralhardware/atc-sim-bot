-- Which Telegram user a session belongs to. A session with no row here is anonymous (owned by its browser sid).
-- A separate table, so the writer needs only CREATE TABLE and INSERT (no ALTER on sessions).
-- The first claim wins: readers take argMin(user_id, claimed_at).

CREATE TABLE atc_sim.session_owner
(
    session_id UUID,
    user_id    Int64,
    claimed_at DateTime64(3, 'UTC')
)
ENGINE = MergeTree
ORDER BY (session_id, claimed_at)
TTL toDateTime(claimed_at) + INTERVAL 97 DAY;
