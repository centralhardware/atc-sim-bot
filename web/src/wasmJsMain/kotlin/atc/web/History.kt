@file:OptIn(ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.runtime.*
import atc.*
import atc.protocol.*
import kotlin.js.ExperimentalWasmJsInterop

/**
 * A recorded session played back on the scope: the track sampled every 2 s, the radio, weather and score events.
 * Read-only: nothing here touches the sim.
 */
class Viewer(val detail: SessionDetailDto) {
    private val frames: List<Pair<Double, List<TrackRowDto>>> = detail.track.groupBy { it.t }.toList().sortedBy { it.first }
    private val weather = detail.events.filter { it.kind == "weather" }
    private val radio = detail.events.filter { it.kind == "radio" }
    val score = detail.events.filter { it.kind == "score" }.map { ScoreEventDto(it.t, it.delta, it.reason, it.cs, it.text) }
    val end: Double = maxOf(detail.meta.durationS, frames.lastOrNull()?.first ?: 0.0)
    var t by mutableStateOf(0.0)
    var playing by mutableStateOf(false)
    var speed by mutableStateOf(4)

    private fun <T> lastAtOrBefore(list: List<T>, time: (T) -> Double, at: Double): Int {
        var lo = 0; var hi = list.size - 1; var ans = -1
        while (lo <= hi) { val mid = (lo + hi) / 2; if (time(list[mid]) <= at) { ans = mid; lo = mid + 1 } else hi = mid - 1 }
        return ans
    }

    fun stateAt(at: Double): StateMsg {
        val all = lastAtOrBefore(frames, { it.first }, at).takeIf { it >= 0 }?.let { frames[it].second }.orEmpty()
        val (onGround, rows) = all.partition { it.phase.startsWith(GROUND_PREFIX) }
        val wx = lastAtOrBefore(weather, { it.t }, at).takeIf { it >= 0 }?.let {
            runCatching { HistoryJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(WxContourDto.serializer()), weather[it].text) }.getOrNull()
        }.orEmpty()
        val sc = score.takeWhile { it.t <= at }
        return StateMsg(
            running = false, speed = speed, paused = !playing, scenario = detail.meta.scenario, time = at,
            score = sc.sumOf { it.delta }, landed = sc.count { it.reason == "landed" }, weather = wx,
            ground = onGround.map { r -> GroundAcDto(r.cs, r.type, r.x, r.y, r.hdg.toDouble(), r.phase.removePrefix(GROUND_PREFIX), r.label) },
            planes = rows.map { r ->
                PlaneDto(r.cs, r.cs, r.type, false, r.x, r.y, r.alt.toDouble(), r.hdg.toDouble(), r.gs.toDouble(), r.gs.toDouble(), r.vs.toDouble(),
                    r.phase, r.label, r.cmdHdg.toDouble(), r.cmdAlt.toDouble(), r.cmdIas.toDouble(), "", r.route, r.rwy.ifEmpty { null },
                    r.emergency.ifEmpty { null }, departure = r.departure, ai = r.ai)
            },
        )
    }

    fun radioAt(at: Double): List<RadioMsg> = radio.takeWhile { it.t <= at }.takeLast(400)
        .mapIndexed { i, e -> RadioMsg(e.t, e.source, e.text, e.cs.firstOrNull(), id = i + 1) }
    fun scoreAt(at: Double): List<ScoreEventDto> = score.takeWhile { it.t <= at }
}

fun dateTime(ms: Long): String = isoUtc(ms.toDouble())
private fun isoUtc(ms: Double): String = js("new Date(ms).toISOString().substring(0, 16).replace('T', ' ') + 'Z'")
