-- The Telegram user moves onto the session row (0 = anonymous, owned by its browser sid), and session_owner goes.
-- Needs, besides CREATE TABLE / INSERT / SELECT: ALTER ADD COLUMN on atc_sim.sessions, DROP TABLE on atc_sim.session_owner.

ALTER TABLE atc_sim.sessions
    ADD COLUMN user_id Int64 DEFAULT 0;

-- each claimed session's latest row again, with its user (the first claim) and a newer updated_at, which
-- ReplacingMergeTree(updated_at) keeps over the old row
INSERT INTO atc_sim.sessions
(
    sid,
    session_id,
    build,
    scenario,
    position,
    timed,
    seed,
    rng_seed,
    started_at,
    updated_at,
    ended,
    end_reason,
    duration_s,
    score,
    landed,
    sep_losses,
    go_arounds,
    missing_handoffs,
    grade,
    cmd_log,
    user_id
)
SELECT
    s.sid,
    s.session_id,
    s.build,
    s.scenario,
    s.position,
    s.timed,
    ifNull(s.seed, 0),
    s.rng_seed,
    s.started_at,
    greatest(s.updated_at, now64(3, 'UTC')),
    s.ended,
    s.end_reason,
    s.duration_s,
    s.score,
    s.landed,
    s.sep_losses,
    s.go_arounds,
    s.missing_handoffs,
    s.grade,
    s.cmd_log,
    o.user_id
FROM atc_sim.sessions AS s FINAL
INNER JOIN
(
    SELECT
        session_id,
        argMin(user_id, claimed_at) AS user_id
    FROM atc_sim.session_owner
    GROUP BY session_id
) AS o ON s.session_id = o.session_id;

DROP TABLE atc_sim.session_owner;
