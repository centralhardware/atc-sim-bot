-- The airport a session was played at; every session recorded before this was at WMKK. Retry-safe.
-- Needs ALTER ADD COLUMN on atc_sim.sessions.

ALTER TABLE atc_sim.sessions
    ADD COLUMN IF NOT EXISTS airport LowCardinality(String) DEFAULT 'WMKK'; -- ICAO code
