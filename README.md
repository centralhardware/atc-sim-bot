# atc-sim-bot

A web-based approach-control simulator for Kuala Lumpur (KUL / WMKK), Singapore Changi (SIN / WSSS), Bangkok Suvarnabhumi (BKK / VTBS), Hong Kong (HKG / VHHH), Dubai (DXB / OMDB), Belgrade (BEG / LYBE), Abu Dhabi (AUH / OMAA), Doha (DOH / OTHH), Moscow Domodedovo (DME / UUDD), Istanbul (IST / LTFM), St Petersburg Pulkovo (LED / ULLI), Novosibirsk (OVB / UNNT) and Seoul Incheon (ICN / RKSI). It is deterministic: physics, pilot behaviour and phraseology are code and data. Command input can additionally go through a small local ONNX classifier (`Nlu.kt`); that is not an LLM.

Modules:
- `shared` (Kotlin Multiplatform, JVM + wasmJs): the sim core, a [KStateMachine](https://github.com/KStateMachine/kstatemachine) state machine per plane (`Fsm.kt`), ICAO phraseology and the phrase parser (`Phrase.kt`), weather, scenarios, and `GameCore` (one controller session: radio, state, scoring). Also the message DTOs between the session and the UI.
- `web`: Compose Multiplatform for Web (Kotlin/Wasm). It runs the sim itself (`LocalSim`), and draws the radar scope, flight strips, radio log, command input and sim controls.
- `server`: Ktor/Netty. It serves the web bundle and what only it has (HTTP):
  - `GET /data/airports/index.json`, `/data/airports/<icao>/{airspace,coastline,ground}.json` (from the database), `/data/scenarios/*.json` (both from the database), `/data/nlu/{vocab,weights}.json`: the sim's data files, including the NLU model, which runs in the browser (`NluModel.kt`, a plain-Kotlin forward pass; after retraining run `python3 tools/nlu_weights.py` to regenerate `weights.json` from `model.onnx`).
  - `GET /live?ap=WSSS&cs=A,B`: the adsb.lol snapshot around the airport, its METAR and adsbdb route data for the given callsigns.
  - `GET /say?v=<voice>&t=<text>`: a pilot line as WAV (Piper voices, cached).
  - `GET /version`: the deployed build.
  - `/sessions…`: session history in ClickHouse (`CH_URL`, `CH_USER`, `CH_PASSWORD`; off when unset). The schema is migrated at startup by Flyway (ClickHouse plugin) from `server/src/main/resources/db/clickhouse/V<n>__<name>.sql`, recorded in `atc_sim.flyway_schema_history`. Never edit an applied migration: add the next version. `ClickHouseHistoryTest` runs them in a container as a user with only the production grants.
  - `/auth/…`: optional login with the Telegram Login Widget (`TG_BOT_USERNAME`, `TG_BOT_TOKEN`, optional `SESSION_SECRET`; off, and the button hidden, when either of the first two is unset). The bot needs `/setdomain` in BotFather. A logged-in player's sessions belong to the Telegram user (`user_id` on `atc_sim.sessions`, 0 = anonymous; V3 moved it there from V2's `session_owner`, which needs ALTER ADD COLUMN on `atc_sim.sessions` and DROP TABLE on `atc_sim.session_owner` for the writer; V4 stores sim time as `t_ms` UInt32 in `track_points` and `session_events`, replacing `track` and `events`, and needs DROP TABLE on those two; V5 moves the run log from the `cmd_log` JSON to rows in `run_log` and adds `sim_version`, `parent_session_id` and `fork_t_ms`, needing ALTER ADD COLUMN and ALTER DROP COLUMN on `atc_sim.sessions`; V6 reorders the track per plane into `plane_track` (codecs chosen by `TrackCodecBenchmark`) and needs DROP TABLE on `atc_sim.track_points`) and follow them to any browser; on login the browser's earlier sessions are attached. The session cookie is HttpOnly, Secure, SameSite=Lax, signed with `SESSION_SECRET` or a key derived from the token, and lasts 30 days.

Commands use the short grammar `H270 L270 R270 A50 FL120 S210 DCT VKL ILS 32L GA HO RS` or full phrases ("Malaysian one two tree, turn left heading two seven zero").

## Running
Env: `PORT` (default 8080). The site is open. Each browser runs its own sim; the open session is saved in localStorage (its start values and a log of ticks and commands) and rebuilt on reload, on the same build. A new deploy reloads an open page only once no session is running.

Airport and scenario data live in the database only: the `atc_sim.airport*` tables and `atc_sim.scenarios` (`V10__scenarios.sql`, each scenario's JSON) (`V8__airports.sql`), one revision per load, the newest served. It gets there through versioned migrations: `V9__Airport_data` loads `db/clickhouse/data/V9__airports.rows` and `V11__Scenario_data` loads `V11__scenarios.rows` (per table, rows as JSONEachRow). To add or change an airport or a scenario, add the next rows file and a one-line class in `AirportTables.kt` (`DATA_MIGRATIONS`); applied migrations are never edited. The server reads them from ClickHouse at startup and serves them under `/data/airports/…`; without ClickHouse configured (tests, a local run) it reads the same migration data. The airport notes (`notes` column) give each airport's sources and simplifications. `AirportTest` checks the data of every airport. Not for real navigation.

## License

AGPL-3.0, see [LICENSE](LICENSE).
