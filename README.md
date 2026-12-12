# atc-sim-bot

A Telegram bot that simulates approach control at Kuala Lumpur (KUL / WMKK). It is fully deterministic: no LLM anywhere. Physics, pilot readbacks and scoring are all code and templates. Built in Kotlin with [ktgbotapi](https://github.com/InsanusMokrassar/ktgbotapi). Each plane is a [KStateMachine](https://github.com/KStateMachine/kstatemachine) state machine (`Fsm.kt`); the physics only reads its phase.

- `/start` opens a `📡 Scope` forum topic with one radar table that the bot keeps editing. Every arrival gets its own `✈️ CALLSIGN · TYPE` topic.
- Commands in a plane's topic: `H270`, `L270`/`R270`, `A50`, `FL120`, `S210`, `DCT VKL`, `ILS 32L`/`ILS 32R`, `GA`, `HO`. Put several on one line, or use the inline buttons.
- `/speed 1|2|4`, `/stop`, `/help`.

Airspace data lives in `src/main/resources/airspace.json`. Runway thresholds come from OurAirports. The STAR fix names are real, but the positions marked `approximate: true` are placeholders, not AIP coordinates. Not for real navigation.

Env: `TELEGRAM_BOT_TOKEN` (required), `ALLOWED_CHAT_ID` (defaults to the owner).
