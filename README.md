# atc-sim-bot

A web-based approach-control simulator for Kuala Lumpur (KUL / WMKK). It is deterministic: physics, pilot behaviour and phraseology are code and data. Command input can additionally go through a small local ONNX classifier (`Nlu.kt`); that is not an LLM.

Modules:
- `shared`: the WebSocket protocol DTOs (Kotlin Multiplatform, JVM + wasmJs).
- `server`: Ktor/Netty. It holds the sim core, a [KStateMachine](https://github.com/KStateMachine/kstatemachine) state machine per plane (`Fsm.kt`), ICAO phraseology and the phrase parser (`Phrase.kt`). It serves the web bundle and `/ws`.
- `web`: Compose Multiplatform for Web (Kotlin/Wasm). Radar scope, flight strips, radio log, command input and sim controls.

## Protocol (`/ws`, JSON text frames, `type` discriminator)
- Server → client: `static` (geometry, once), `state` (every tick), `radio` (transmissions and alerts; `from` is atc, pilot, emergency, alert or system), `error`.
- Client → server: `control` (`action`: start, stop or speed with `value` 1/2/4), `cmd` (`text`, optional `callsign`).

Commands use the short grammar `H270 L270 R270 A50 FL120 S210 DCT VKL ILS 32L GA HO RS` or full phrases ("Malaysian one two tree, turn left heading two seven zero").

## Running
Env: `PORT` (default 8080). The site is open. Each browser gets its own sim, keyed by a random id kept in localStorage and passed as `/ws?sid=`. At most 20 sims exist at once; one with no connection for 10 minutes is dropped.

Airspace data lives in `server/src/main/resources/airspace.json`. Runway thresholds come from OurAirports. The STAR fix names are real, but positions marked `approximate` and the STAR leg designs are simplified. Not for real navigation.
