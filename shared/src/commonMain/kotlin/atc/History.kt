package atc

import atc.protocol.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * One session in the history: what it was and how it went. With [rngSeed], [seed], [scenario], [position], [timed] and
 * [simVersion] it is its RunSpec: with its log ([LogRowDto]) it re-runs exactly on the same [SIM_VERSION].
 * [parentSessionId] (empty: none) and [forkTMs]: the recording it was continued from, and where.
 */
@Serializable
data class SessionMetaDto(
    val sessionId: String, val build: String, val scenario: String, val position: String, val timed: Boolean,
    val seed: Long? = null, val rngSeed: Long = 0, val startedAt: Long, val ended: Boolean = false, val endReason: String = "",
    val durationS: Double = 0.0, val score: Int = 0, val landed: Int = 0, val sepLosses: Int = 0, val goArounds: Int = 0,
    val missingHandoffs: Int = 0, val grade: String = "", val simVersion: Int = 0,
    val parentSessionId: String = "", val forkTMs: Long = 0,
)

/** The RunSpec these columns hold (the classic sim is the one run with no scenario id). */
fun SessionMetaDto.runSpec() = RunSpec(scenario.takeIf { it != Scenario.CLASSIC.id }, position == "departure", seed, rngSeed, timed, build, simVersion)

/** One entry of a run's log, in order ([seq]): kind "t" = [n] ticks of [dtMs], kind "c" = a command ([nlu]: Cmds as JSON, or ""). */
@Serializable
data class LogRowDto(
    val seq: Int, val kind: String, val dtMs: Int = 0, val n: Int = 0, val callsign: String = "", val text: String = "", val nlu: String = "",
)

fun LogEntry.toRow(seq: Int) = when (this) {
    is LogEntry.Ticks -> LogRowDto(seq, "t", dtMs = kotlin.math.round(dt * 1000).toInt(), n = n)
    is LogEntry.Command -> LogRowDto(seq, "c", callsign = callsign.orEmpty(), text = text,
        nlu = nlu?.let { HistoryJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Cmd.serializer()), it) }.orEmpty())
}

fun LogRowDto.toEntry(): LogEntry? = when (kind) {
    "t" -> LogEntry.Ticks(dtMs / 1000.0, n)
    "c" -> LogEntry.Command(callsign.ifEmpty { null }, text,
        nlu.takeIf { it.isNotEmpty() }?.let { runCatching { HistoryJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Cmd.serializer()), it) }.getOrNull() })
    else -> null
}

/** A plane as recorded every [TRACK_EVERY_S] seconds of sim time: what the scope needs to draw it again. */
@Serializable
data class TrackRowDto(
    val t: Double, val cs: String, val type: String, val x: Double, val y: Double, val alt: Int, val hdg: Int, val gs: Int,
    val vs: Int, val cmdAlt: Int, val cmdHdg: Int, val cmdIas: Int, val phase: String, val label: String,
    val rwy: String = "", val route: String = "", val ai: Boolean = false, val departure: Boolean = false, val emergency: String = "",
)

/** Something that happened: [kind] radio (source atc/pilot/…), score (delta, reason), weather (contours JSON) or atis. */
@Serializable
data class EventRowDto(
    val t: Double, val kind: String, val source: String = "", val cs: List<String> = emptyList(), val delta: Int = 0,
    val reason: String = "", val text: String,
)

/** POST /sessions/{id}: the session's current summary and the rows recorded since the last upload. */
@Serializable
data class UploadDto(val meta: SessionMetaDto, val track: List<TrackRowDto> = emptyList(), val events: List<EventRowDto> = emptyList(),
    /** Log entries from the last one sent before (it may have grown) onward. */
    val log: List<LogRowDto> = emptyList())

/** GET /sessions/{id}: everything recorded, for the viewer. */
@Serializable
data class SessionDetailDto(val meta: SessionMetaDto, val track: List<TrackRowDto>, val events: List<EventRowDto>, val log: List<LogRowDto> = emptyList())

const val TRACK_EVERY_S = 2.0
const val WEATHER_EVERY_S = 10.0

val HistoryJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }

/**
 * Records a session for the history, from the outside: after each step it reads the sim (planes every 2 s, weather
 * every 10 s) and the new radio and score lines. Rows up to [uploadedUntil] were sent already: a session rebuilt
 * from its log records again only what came after.
 */
class Recorder(private val core: GameCore, val sessionId: String, val startedAt: Long, var uploadedUntil: Double = -1.0,
    private val parentSessionId: String = "", private val forkTMs: Long = 0) {
    /** Log entries sent so far (the last of them is sent again: a tick run grows). */
    private var logSent = 0
    private val track = mutableListOf<TrackRowDto>()
    private val events = mutableListOf<EventRowDto>()
    private var nextSample = 0.0
    private var nextWx = 0.0
    private var radioSeen = 0
    private var scoreSeen = 0
    private var lastAtis = ""

    fun afterStep() {
        val s = core.sim ?: return
        val t = s.simTime
        val fresh = t > uploadedUntil
        if (t >= nextSample) {
            if (fresh) core.planeDtos(s).forEach { p ->
                track += TrackRowDto(t, p.cs, p.type, (p.x * 1000).roundToInt() / 1000.0, (p.y * 1000).roundToInt() / 1000.0,
                    p.alt.roundToInt(), p.hdg.roundToInt(), p.gs.roundToInt(), p.vs.roundToInt(), p.cmdAlt.roundToInt(),
                    p.cmdHdg.roundToInt(), p.cmdIas.roundToInt(), p.phase, p.label, p.rwy.orEmpty(), p.origin, p.ai, p.departure,
                    p.emergency.orEmpty())
            }
            nextSample = (floor(t / TRACK_EVERY_S) + 1) * TRACK_EVERY_S
        }
        if (t >= nextWx) {
            if (fresh) events += EventRowDto(t, "weather", text = HistoryJson.encodeToString(core.weatherDtos(s)))
            nextWx = (floor(t / WEATHER_EVERY_S) + 1) * WEATHER_EVERY_S
        }
        // radio: everything new since the last step (ids only grow; the deque keeps the last 500)
        for (m in core.radio) if (m.id > radioSeen) {
            radioSeen = m.id
            if (m.t > uploadedUntil) events += EventRowDto(m.t, "radio", m.from, listOfNotNull(m.cs), text = m.text)
        }
        while (scoreSeen < s.scoreEvents.size) {
            val e = s.scoreEvents[scoreSeen++]
            if (e.t > uploadedUntil) events += EventRowDto(e.t, "score", "", e.cs, e.delta, e.reason, e.text)
        }
        if (s.atis != lastAtis) { lastAtis = s.atis; if (fresh) events += EventRowDto(t, "atis", text = s.atisText()) }
    }

    /** The rows since the last upload and the session's summary now; null if nothing new. */
    fun take(log: List<LogEntry>, force: Boolean = false): UploadDto? {
        val s = core.sim ?: return null
        val spec = core.spec ?: return null
        if (!force && track.isEmpty() && events.isEmpty() && log.size <= logSent) return null
        val from = (logSent - 1).coerceAtLeast(0)
        val rows = log.drop(from).mapIndexed { i, e -> e.toRow(from + i) }
        logSent = log.size
        val sum = summary(s, core.endReason ?: "")
        val up = UploadDto(
            SessionMetaDto(sessionId, spec.build, s.scenario.id, if (spec.departure) "departure" else "approach", spec.timed,
                spec.seed, spec.rngSeed, startedAt, ended = !core.running, endReason = core.endReason.orEmpty(), durationS = s.simTime,
                score = s.score, landed = s.landed, sepLosses = s.sepLosses, goArounds = s.goArounds,
                missingHandoffs = s.missingHandoffs, grade = sum.grade, simVersion = spec.sim,
                parentSessionId = parentSessionId, forkTMs = forkTMs),
            track.toList(), events.toList(), rows,
        )
        track.clear(); events.clear()
        uploadedUntil = s.simTime
        return up
    }
}
