package atc.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** WebSocket protocol, /ws. Every frame is one JSON object; "type" is the discriminator. */
val ProtocolJson = Json { classDiscriminator = "type"; ignoreUnknownKeys = true; encodeDefaults = true }

// ---- server → client ----

@Serializable sealed interface ServerMsg

@Serializable data class RunwayDto(val id: String, val x: Double, val y: Double, val course: Double, val active: Boolean, val departures: Boolean = false)
/** A closed runway: its name and ends, NM around the ARP. */
@Serializable data class ClosedRunwayDto(val id: String, val x: Double, val y: Double, val endX: Double, val endY: Double)
@Serializable data class FixDto(val name: String, val x: Double, val y: Double, val entry: Boolean)
@Serializable data class StarDto(val name: String, val runway: String, val legs: List<String>)

/** Sent once on connect: airspace geometry in NM around the ARP, x east, y north. */
@Serializable @SerialName("static")
data class StaticMsg(
    val sectorNm: Double, val runways: List<RunwayDto>, val fixes: List<FixDto>, val stars: List<StarDto>,
    /** Video map coastline polylines, each a list of [x, y] NM points. */
    val coastline: List<List<List<Double>>> = emptyList(),
    val approaches: List<ApproachDto> = emptyList(),
    val scenarios: List<ScenarioDto> = emptyList(),
    val credits: List<String> = emptyList(),
    val ground: GroundMapDto? = null,
    /** The server's [BUILD_ID]; a client built from another commit reloads. */
    val build: String = "",
    /** The airport shown, and those to choose from. */
    val airport: String = "", val iata: String = "", val airports: List<AirportDto> = emptyList(),
    val closedRunways: List<ClosedRunwayDto> = emptyList(),
) : ServerMsg

@Serializable data class AirportDto(val icao: String, val iata: String, val city: String)

/** The airport for the ground view, in NM: taxiway segments [x1, y1, x2, y2], stands, outlines. */
@Serializable
data class GroundMapDto(
    val taxiways: List<List<Double>>, val runways: List<List<List<Double>>>, val stands: List<StandDto>,
    val aprons: List<List<List<Double>>>, val terminals: List<List<List<Double>>>,
)

@Serializable
data class StandDto(val ref: String, val x: Double, val y: Double)

/** A landed aircraft on the ground: [stage] ROLLOUT, TAXI_IN, PARKED. */
@Serializable
data class GroundAcDto(val cs: String, val type: String, val x: Double, val y: Double, val hdg: Double, val stage: String, val stand: String)

@Serializable
data class ScenarioDto(val id: String, val name: String, val description: String, val timeLimitMin: Double? = null, val real: Boolean = false)

/** End of a session: what happened and how well. [grade] is S/A/B/C/D. */
@Serializable @SerialName("summary")
data class SummaryMsg(
    val scenario: String, val scenarioName: String, val reason: String, val durationS: Double,
    val landed: Int, val avgSpacingNm: Double?, val targetSpacingNm: Double?,
    val sepLosses: Int, val goArounds: Int, val missingHandoffs: Int, val score: Int, val grade: String,
    /** The traffic seed (real-traffic scenarios): start with it again for the same session; 0 = exact recording. */
    val seed: Long? = null,
    /** Timed (score) run: only these set a "best". */
    val timed: Boolean = true,
    /** Every score change of the session, in order. */
    val events: List<ScoreEventDto> = emptyList(),
    /** Per aircraft you worked, for the debrief. */
    val flights: List<FlightDebriefDto> = emptyList(),
) : ServerMsg

/** One aircraft in the end-of-session debrief: its points, miles flown against the published route, delay and workload. */
@Serializable
data class FlightDebriefDto(
    val cs: String, val departure: Boolean, val points: Int, val trackNm: Int, val nominalNm: Int? = null,
    val delayS: Int = 0, val instructions: Int = 0, val levelOffs: Int = 0, val outcome: String = "",
)

/**
 * One score change: [delta] points at sim time [t] for [reason] (a code: landed, handoff, departed, go_around,
 * left_sector, left_low, sep_loss, wake, unanswered, collision), the planes involved and what happened.
 */
@Serializable
data class ScoreEventDto(val t: Double, val delta: Int, val reason: String, val cs: List<String>, val text: String)

/** Score changes since the last one sent (on restore: all of them). */
@Serializable @SerialName("score")
data class ScoreMsg(val events: List<ScoreEventDto>) : ServerMsg

/** An instrument approach for the scope: fix-name paths from each IAF to the FAF, altitudes, missed approach hold. */
@Serializable
data class ApproachDto(
    val name: String, val runway: String, val paths: List<List<String>>, val alts: Map<String, Int>,
    val missedFix: String, val missedAlt: Int, val holdInbound: Double, val holdLeft: Boolean = false,
)

@Serializable data class PlaneDto(
    val cs: String, val spoken: String, val type: String, val heavy: Boolean,
    val x: Double, val y: Double, val alt: Double, val hdg: Double, val ias: Double, val gs: Double, val vs: Double,
    val phase: String, val label: String,
    val cmdHdg: Double, val cmdAlt: Double, val cmdIas: Double,
    val star: String, val origin: String, val rwy: String? = null, val emergency: String? = null, val approach: String? = null,
    val departure: Boolean = false,
    /** Worked by the other (AI) controller position: drawn dimmed, not selectable. */
    val ai: Boolean = false,
)

/** Sent every tick and after every change. */
/** One weather radar contour: [level] 1 light, 2 moderate, 3 heavy, 4 extreme. */
@Serializable
data class WxContourDto(val level: Int, val pts: List<List<Double>>)

/** One departure before take-off, as tower sees it; [release] "" when none is needed. */
@Serializable data class TowerDepDto(val cs: String, val rwy: String, val stage: String, val release: String = "", val waitS: Int = 0)
@Serializable data class GapDto(val rwy: String, val after: String, val nm: Int, val dep: String)
@Serializable data class TowerDto(val queue: List<TowerDepDto> = emptyList(), val gaps: List<GapDto> = emptyList(), val stopped: Boolean = false)

@Serializable @SerialName("state")
data class StateMsg(
    val running: Boolean, val speed: Int, val paused: Boolean = false,
    val scenario: String = "", val timeLeftS: Double? = null,
    val ground: List<GroundAcDto> = emptyList(),
    /** Tower's side: the departure queue and what it asked you for. */
    val tower: TowerDto? = null,
    /** Live mode banner: "LIVE 06:40Z · ok" or the feed problem. */
    val live: String? = null,
    val time: Double = 0.0, val score: Int = 0, val landed: Int = 0, val info: String = "",
    val windFrom: Int = 0, val windKt: Int = 0, val qnh: Int = 1013,
    /** Gust (METAR style: only when 10 kt+ above the mean), field visibility (m) and ceiling (ft). */
    val windGust: Int? = null, val visibility: Int = 9999, val ceiling: Int = 3000,
    val gameOver: String? = null,
    val conflicts: List<List<String>> = emptyList(),
    val runwayBusy: Map<String, Double> = emptyMap(),
    val notes: List<String> = emptyList(),
    /** Weather radar contours, lowest level first: closed polygons of [x, y] NM points. */
    val weather: List<WxContourDto> = emptyList(),
    val planes: List<PlaneDto> = emptyList(),
) : ServerMsg

/** A radio transmission or a system line. from: atc | pilot | emergency | alert | system. */
@Serializable @SerialName("radio")
/** [id] matches the binary audio frame (4-byte id + WAV) sent for pilot lines when voice is on. */
data class RadioMsg(val t: Double, val from: String, val text: String, val cs: String? = null, val id: Int = 0) : ServerMsg

/** Pilot audio for radio message [id] is ready: fetch [url] (a WAV, content-addressed, cacheable). */
@Serializable @SerialName("audio")
data class AudioMsg(val id: Int, val url: String) : ServerMsg

@Serializable @SerialName("error")
data class ErrorMsg(val text: String) : ServerMsg

// ---- client → server ----

@Serializable sealed interface ClientMsg

/** action: start | stop | speed (value 1, 2 or 4). */
@Serializable @SerialName("control")
data class ControlMsg(val action: String, val value: Int? = null, val scenario: String? = null, val seed: Long? = null,
    /** start: run to the scenario's time limit (a score run); false = until stopped. */
    val timed: Boolean = false) : ClientMsg

/** A controller transmission. Without callsign the text must begin with one ("MAS123 H270", "Malaysian one two tree, …"). */
/** Freeze the sim (no movement, spawns, timers or weather); commands are still applied. */
@Serializable @SerialName("pause") data object PauseMsg : ClientMsg
@Serializable @SerialName("resume") data object ResumeMsg : ClientMsg

@Serializable @SerialName("cmd")
data class CommandMsg(val text: String, val callsign: String? = null) : ClientMsg
