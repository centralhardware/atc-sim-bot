@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import atc.protocol.Field
import atc.protocol.quickCommand
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.offset
import atc.protocol.PlaneDto
import kotlinx.coroutines.delay
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.math.*

// TopSky-like palette: dark grey-blue video map, muted map lines, bright assumed targets.
private val MAP_BG = Color(0xFF1C2631)
private val MAP_LINE = Color(0xFF3B4B5D)
private val COAST = Color(0xFF55687C)
private val RWY = Color(0xFFB8C4D0)
private val FIX = Color(0xFF6F8296)
/** Fix and procedure names: brighter and larger than the symbols, to read against the map. */
private val FIX_TEXT = Color(0xFFA9B9CA)
private val APPROACH_TEXT = Color(0xFF7FA898)
private val STAR = Color(0xFF34465A)
private val ASSUMED = Color(0xFFE8F4EC)
private val UNCONCERNED = Color(0xFF8A9AAB)
private val SELECTED = Color(0xFF6FE3FF)
private val STCA = Color(0xFFFF4040)
private val EMERGENCY = Color(0xFFFFA040)
private val TOOL = Color(0xFFFFE066)
private val INFO = Color(0xFFB0C0D0)
private val ALERT_WX = Color(0xFFE0A030)
/** Weather radar levels on the dark scope (muted, TopSky-like): light, moderate, heavy, extreme. */
private val WX_LEVELS = listOf(Color(0xFF2F5F7A), Color(0xFF3F8A5A), Color(0xFFB09A35), Color(0xFFB0485A))
private val APPROACH = Color(0xFF4A6A5E)
private val SCORE_UP = Color(0xFF7FE08A)
private const val SCORE_FLASH_MS = 4000.0

private fun utcClock(): String = js("new Date().toISOString().substring(11, 19)")

/** The 8 data-block positions around the target, clockwise from north. */
private val BLOCK_DIRS = (0 until 8).map { i -> val a = i * PI / 4; Offset(sin(a).toFloat(), -cos(a).toFloat()) }

private class BlockHit(val cs: String, val body: Rect, val fields: Map<Field, Rect>)

@Composable
fun Scope(store: Store, mono: FontFamily, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    var scale by remember { mutableStateOf(9f) } // px per NM
    var pan by remember { mutableStateOf(Offset.Zero) } // NM at the view centre
    var size by remember { mutableStateOf(Size.Zero) }
    var vectorMin by remember { mutableStateOf(1) }
    var showApproaches by remember { mutableStateOf(true) }
    val blockPos = remember { mutableStateMapOf<String, Int>() } // cs → index into BLOCK_DIRS
    var tool by remember { mutableStateOf<Pair<Offset, Offset>?>(null) } // range/bearing line, NM
    var quick by remember { mutableStateOf<Pair<String, Field>?>(null) }
    var quickAt by remember { mutableStateOf(Offset.Zero) }
    var blink by remember { mutableStateOf(false) }
    var clock by remember { mutableStateOf(utcClock()) }
    val hits = remember { mutableListOf<BlockHit>() }
    val planes by rememberUpdatedState(store.state.planes)

    val paused by rememberUpdatedState(store.state.paused)
    LaunchedEffect(Unit) { while (true) { delay(500); blink = !blink; if (!paused) clock = utcClock() } }

    fun toScreen(x: Double, y: Double) = Offset(size.width / 2 + ((x - pan.x) * scale).toFloat(), size.height / 2 - ((y - pan.y) * scale).toFloat())
    fun toWorld(o: Offset) = Offset(pan.x + (o.x - size.width / 2) / scale, pan.y - (o.y - size.height / 2) / scale)

    Box(modifier.background(MAP_BG).onSizeChanged { size = Size(it.width.toFloat(), it.height.toFloat()) }) {
        // ---- static video map, cached: rebuilt only when the view or the map changes ----
        val static = store.static
        val approachesOn = showApproaches
        Box(Modifier.fillMaxSize().drawWithCache {
            // approach procedures: IAF → IF → FAF → threshold, the missed approach to its hold
            val app = Path()
            val appLabelList = mutableListOf<Pair<Offset, String>>()
            if (static != null && approachesOn) {
                val fixes = static.fixes.associateBy { it.name }
                for (a in static.approaches) {
                    val r = static.runways.firstOrNull { it.id == a.runway } ?: continue
                    for (path in a.paths) {
                        path.mapNotNull { fixes[it] }.forEachIndexed { i, f -> val o = toScreen(f.x, f.y); if (i == 0) app.moveTo(o.x, o.y) else app.lineTo(o.x, o.y) }
                        toScreen(r.x, r.y).let { app.lineTo(it.x, it.y) }
                    }
                    fixes[a.missedFix]?.let { m ->
                        val t = toScreen(r.x, r.y); app.moveTo(t.x, t.y); toScreen(m.x, m.y).let { app.lineTo(it.x, it.y) }
                        // racetrack sketch: inbound leg towards the fix, 4 NM long
                        val ux = sin(a.holdInbound * PI / 180); val uy = cos(a.holdInbound * PI / 180)
                        val side = if (a.holdLeft) -1.5 else 1.5 // pattern on the turn side of the inbound leg
                        val px = cos(a.holdInbound * PI / 180) * side; val py = -sin(a.holdInbound * PI / 180) * side
                        val p1 = toScreen(m.x - ux * 4, m.y - uy * 4); val p2 = toScreen(m.x + px, m.y + py); val p3 = toScreen(m.x + px - ux * 4, m.y + py - uy * 4)
                        val o = toScreen(m.x, m.y)
                        app.moveTo(p1.x, p1.y); app.lineTo(o.x, o.y); app.lineTo(p2.x, p2.y); app.lineTo(p3.x, p3.y); app.lineTo(p1.x, p1.y)
                        appLabelList += toScreen(m.x, m.y) + Offset(5f, 2f) to "MA ${a.missedAlt / 100}"
                    }
                    for ((fx, alt) in a.alts) fixes[fx]?.let { appLabelList += toScreen(it.x, it.y) + Offset(5f, 2f) to "A${alt / 100}" }
                }
            }
            // one label per point: approaches sharing a fix (Hong Kong 07L and 07R at LIMES) would print "MA 45" and "A30" over each other
            val appLabels = appLabelList.groupBy({ it.first }, { it.second }).map { (o, t) -> o to t.distinct().sortedBy { it.startsWith("MA") }.joinToString("  ") }
            val coast = Path()
            static?.coastline?.forEach { line ->
                line.forEachIndexed { i, p -> val o = toScreen(p[0], p[1]); if (i == 0) coast.moveTo(o.x, o.y) else coast.lineTo(o.x, o.y) }
            }
            val stars = Path()
            if (static != null) {
                val fixes = static.fixes.associateBy { it.name }
                for (s in static.stars) s.legs.mapNotNull { fixes[it] }.forEachIndexed { i, f ->
                    val o = toScreen(f.x, f.y); if (i == 0) stars.moveTo(o.x, o.y) else stars.lineTo(o.x, o.y)
                }
            }
            val label = TextStyle(fontFamily = mono, fontSize = 10.sp, color = FIX)
            onDrawBehind {
                drawPath(coast, COAST, style = Stroke(1.2f))
                val c = toScreen(0.0, 0.0)
                // range rings every 10 NM out to the sector boundary (dashed)
                val sector = (static?.sectorNm ?: 60.0).toInt()
                for (r in 10..sector step 10) drawCircle(MAP_LINE, r * scale, c, style = Stroke(if (r == sector) 1.6f else 0.6f,
                    pathEffect = if (r == sector) PathEffect.dashPathEffect(floatArrayOf(12f, 6f)) else null))
                drawPath(stars, STAR, style = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 5f))))
                drawPath(app, APPROACH, style = Stroke(1f))
                for ((o, t) in appLabels) drawText(measurer, t, o, label.copy(color = APPROACH_TEXT, fontSize = 10.sp))
                // closed runways: dim, a cross at each end, no centreline
                static?.closedRunways?.forEach { r ->
                    val a = toScreen(r.x, r.y); val b = toScreen(r.endX, r.endY)
                    drawLine(MAP_LINE, a, b, 3f)
                    for (e in listOf(a, b)) {
                        drawLine(FIX, Offset(e.x - 5f, e.y - 5f), Offset(e.x + 5f, e.y + 5f), 1.5f)
                        drawLine(FIX, Offset(e.x - 5f, e.y + 5f), Offset(e.x + 5f, e.y - 5f), 1.5f)
                    }
                    drawText(measurer, "${r.id} CLOSED", Offset((a.x + b.x) / 2 + 7f, (a.y + b.y) / 2 - 6f), label.copy(fontSize = 9.sp))
                }
                static?.runways?.forEach { r ->
                    val ux = sin(r.course * PI / 180); val uy = cos(r.course * PI / 180)
                    drawLine(RWY, toScreen(r.x, r.y), toScreen(r.x + ux * 2.2, r.y + uy * 2.2), 3f)
                    if (r.active) {
                        drawLine(MAP_LINE, toScreen(r.x, r.y), toScreen(r.x - ux * 20, r.y - uy * 20), 1f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)))
                        for (nm in 1..20) {
                            val t = toScreen(r.x - ux * nm, r.y - uy * nm)
                            val len = if (nm % 5 == 0) 6f else 2.5f
                            val px = (uy * len).toFloat(); val py = (ux * len).toFloat()
                            drawLine(MAP_LINE, Offset(t.x - px, t.y - py), Offset(t.x + px, t.y + py), 1f)
                        }
                    }
                    if (r.active || r.departures) {
                        // beside the threshold, on the runway's own side: a left runway's label to its left, so close parallels don't overlap
                        val side = if (r.id.endsWith("L")) -1.0 else 1.0
                        val px = uy * side; val py = -ux * side
                        val t = measurer.measure(if (r.active) r.id else "${r.id} DEP", label.copy(color = RWY)) // departures only: no centreline, the label marks it in use
                        val at = toScreen(r.x - ux * 0.3, r.y - uy * 0.3) + Offset((px * 7).toFloat(), (-py * 7).toFloat())
                        drawText(t, topLeft = Offset(if (px < 0) at.x - t.size.width else at.x, at.y - t.size.height / 2f))
                    }
                }
                // fix names take the first free corner around their symbol, so fixes that nearly coincide (Bangkok OBDIP and BS507)
                // or sit by an approach label don't print over each other
                val taken = appLabels.map { (o, t) -> Rect(o, measurer.measure(t, label.copy(fontSize = 10.sp)).size.let { Size(it.width.toFloat(), it.height.toFloat()) }) }.toMutableList()
                val fixStyle = label.copy(color = FIX_TEXT, fontSize = 11.sp)
                static?.fixes?.forEach { f ->
                    val o = toScreen(f.x, f.y)
                    triangle(o, FIX)
                    val t = measurer.measure(f.name, fixStyle); val w = t.size.width.toFloat(); val h = t.size.height.toFloat()
                    val corners = listOf(Offset(6f, -h - 2f), Offset(6f, 3f), Offset(-w - 6f, -h - 2f), Offset(-w - 6f, 3f))
                    val box = corners.map { Rect(o + it, Size(w, h)) }.firstOrNull { r -> taken.none { it.overlaps(r) } } ?: Rect(o + corners[0], Size(w, h))
                    taken += box
                    drawText(t, topLeft = box.topLeft)
                }
            }
        })

        // ---- dynamic layer: targets, data blocks, tools ----
        Canvas(
            Modifier.fillMaxSize()
                .onPointerEvent(PointerEventType.Scroll) { e ->
                    val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                    scale = (scale * if (dy > 0) 0.88f else 1.12f).coerceIn(2f, 80f)
                }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitPointerEvent()
                            if (down.type != PointerEventType.Press) continue
                            val pos = down.changes.first().position
                            val measure = down.buttons.isSecondaryPressed || down.keyboardModifiers.isShiftPressed
                            val hit = hits.lastOrNull { it.body.contains(pos) }
                            val field = hit?.fields?.entries?.firstOrNull { it.value.contains(pos) }?.key
                            var last = pos
                            var moved = false
                            if (measure) tool = toWorld(pos) to toWorld(pos)
                            while (true) {
                                val ev = awaitPointerEvent()
                                val ch = ev.changes.first()
                                if (ev.type == PointerEventType.Move) {
                                    val d = ch.position - last
                                    if ((ch.position - pos).getDistance() > 4f) moved = true
                                    last = ch.position
                                    when {
                                        measure -> tool = tool?.first?.let { it to toWorld(ch.position) }
                                        hit == null -> pan = Offset(pan.x - d.x / scale, pan.y + d.y / scale)
                                    }
                                }
                                if (ev.type == PointerEventType.Release || !ch.pressed) break
                            }
                            if (measure) continue
                            // a quick-input box open: any other click closes it (a field click reopens it below)
                            val wasQuick = quick; quick = null
                            when {
                                // drag a data block: snap to the nearest of the 8 positions
                                hit != null && moved -> planes.firstOrNull { it.cs == hit.cs }?.let { p ->
                                    val dir = last - toScreen(p.x, p.y)
                                    val n = dir / max(dir.getDistance(), 1f)
                                    blockPos[p.cs] = BLOCK_DIRS.indices.maxBy { BLOCK_DIRS[it].x * n.x + BLOCK_DIRS[it].y * n.y }
                                }
                                hit != null && field != null -> { store.selected = hit.cs; quick = hit.cs to field; quickAt = pos }
                                hit != null -> {
                                    store.selected = hit.cs
                                    // clicking another aircraft while a box is open moves the box to it
                                    if (wasQuick != null && wasQuick.first != hit.cs) { quick = hit.cs to wasQuick.second; quickAt = pos }
                                }
                                !moved -> {
                                    tool = null
                                    val near = planes.filter { !it.ai }.minByOrNull { (toScreen(it.x, it.y) - pos).getDistance() }
                                    if (near != null && (toScreen(near.x, near.y) - pos).getDistance() < 14f) store.selected = near.cs
                                }
                            }
                        }
                    }
                }
        ) {
            hits.clear()
            // weather radar: filled intensity contours, light → extreme, under the traffic
            if (store.showWx) for (cell in store.state.weather) {
                val path = Path()
                cell.pts.forEachIndexed { i, pt -> val o = toScreen(pt[0], pt[1]); if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y) }
                path.close()
                val c = WX_LEVELS[(cell.level - 1).coerceIn(0, 3)]
                drawPath(path, c.copy(alpha = 0.22f + 0.06f * cell.level))
                drawPath(path, c.copy(alpha = 0.7f), style = Stroke(1f))
            }
            val conflicted = store.state.conflicts.flatten().toSet()
            val mine = planes.filter { !it.ai }
            for (p in planes) {
                // AI traffic well clear of all of ours (15 NM or 5000 ft) fades further back, so the scope stays readable
                val clear = p.ai && mine.none { hypot(it.x - p.x, it.y - p.y) < 15 && abs(it.alt - p.alt) < 5000 }
                val c = colour(p, store.selected, conflicted, blink).let { if (clear && p.cs !in conflicted) it.copy(alpha = 0.28f) else it }
                drawTarget(p, measurer, mono, ::toScreen, vectorMin, store.trails[p.cs], blockPos[p.cs] ?: 1, c, if (p.ai) mutableListOf() else hits)
            }
            // the latest score change: its points float by the plane(s), its text as a toast, for a few seconds
            store.lastScore?.takeIf { wallMs() - it.second < SCORE_FLASH_MS }?.first?.let { ev ->
                val col = if (ev.delta > 0) SCORE_UP else STCA
                val pts = if (ev.delta > 0) "+${ev.delta}" else "−${-ev.delta}"
                for (cs in ev.cs) planes.firstOrNull { it.cs == cs }?.let { p ->
                    drawText(measurer, pts, toScreen(p.x, p.y) + Offset(-28f, -22f), TextStyle(fontFamily = mono, fontSize = 13.sp, color = col, fontWeight = FontWeight.Medium))
                }
                val toast = measurer.measure("$pts  ${ev.text}", TextStyle(fontFamily = mono, fontSize = 12.sp, color = col, fontWeight = FontWeight.Medium))
                val at = Offset((this.size.width - toast.size.width) / 2, 12f)
                drawRect(MAP_BG.copy(alpha = 0.85f), at - Offset(8f, 4f), Size(toast.size.width + 16f, toast.size.height + 8f))
                drawText(toast, topLeft = at)
            }
            tool?.let { (a, b) ->
                val sa = toScreen(a.x.toDouble(), a.y.toDouble()); val sb = toScreen(b.x.toDouble(), b.y.toDouble())
                drawLine(TOOL, sa, sb, 1.2f)
                val dx = (b.x - a.x).toDouble(); val dy = (b.y - a.y).toDouble()
                val brg = ((atan2(dx, dy) * 180 / PI) + 360) % 360
                drawText(measurer, "%03d° %s NM".fmt(brg.roundToInt().let { if (it == 0) 360 else it }, (hypot(dx, dy) * 10).roundToInt() / 10.0),
                    sb + Offset(8f, 4f), TextStyle(fontFamily = mono, fontSize = 11.sp, color = TOOL))
            }
            // range scale
            drawLine(INFO, Offset(16f, this.size.height - 16f), Offset(16f + 10 * scale, this.size.height - 16f), 1.5f)
            drawText(measurer, "10 NM", Offset(18f, this.size.height - 32f), TextStyle(fontFamily = mono, fontSize = 10.sp, color = INFO))
        }

        // ---- corner info ----
        val s = store.state
        Column(Modifier.align(androidx.compose.ui.Alignment.TopStart).padding(10.dp)) {
            Text("$clock UTC", color = INFO, fontSize = 14.sp)
            Text("QNH ${s.qnh}  WIND %03d/%02d".fmt(s.windFrom.let { if (it == 0) 360 else it }, s.windKt) + (s.windGust?.let { "G$it" } ?: ""), color = INFO, fontSize = 12.sp)
            Text("VIS ${if (s.visibility >= 9999) "10KM+" else "${s.visibility}M"}  CLG ${s.ceiling}FT", color = if (s.visibility < 5000 || s.ceiling < 1500) ALERT_WX else INFO, fontSize = 12.sp)
            Text("RWY ${store.static?.runways?.filter { it.active || it.departures }?.joinToString(" ") { it.id } ?: "-"}  ATIS ${s.info.ifEmpty { "-" }}  SIM ${s.speed}x", color = INFO, fontSize = 12.sp)
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("VECTOR", color = UNCONCERNED, fontSize = 11.sp)
                for (m in 1..3) Text("${m}′", color = if (vectorMin == m) SELECTED else UNCONCERNED, fontSize = 11.sp,
                    modifier = Modifier.border(1.dp, if (vectorMin == m) SELECTED else MAP_LINE).clickable { vectorMin = m }.padding(horizontal = 5.dp))
            }
            Text("APP", color = if (showApproaches) SELECTED else UNCONCERNED, fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp).border(1.dp, if (showApproaches) SELECTED else MAP_LINE).clickable { showApproaches = !showApproaches }.padding(horizontal = 5.dp))
            Text("right-drag or shift-drag: range/bearing", color = MAP_LINE, fontSize = 10.sp)
        }

        if (store.state.paused && store.state.running) Text(
            "PAUSED", color = TOOL, fontSize = 28.sp,
            modifier = Modifier.align(androidx.compose.ui.Alignment.TopCenter).padding(top = 18.dp)
                .background(Color(0xCC111A23)).border(1.dp, TOOL).padding(horizontal = 18.dp, vertical = 6.dp),
        )

        // ---- quick input from a data-block field ----
        quick?.let { (cs, field) ->
            val state = remember(cs, field) { TextFieldState() }
            val focus = remember(cs, field) { FocusRequester() }
            var wasFocused by remember(cs, field) { mutableStateOf(false) }
            LaunchedEffect(cs, field) { focus.requestFocus() }
            fun submit() { quickCommand(field, state.text.toString())?.let { store.commandFor(cs, it) }; quick = null }
            Row(
                Modifier.offset { IntOffset(quickAt.x.roundToInt() + 8, quickAt.y.roundToInt() + 8) }
                    .background(Color(0xFF0F161E)).border(1.dp, SELECTED).padding(6.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text("$cs ${field.name.lowercase()} ", color = SELECTED, fontSize = 12.sp)
                BasicTextField(
                    state = state, lineLimits = TextFieldLineLimits.SingleLine,
                    // digits only, at most 3
                    inputTransformation = InputTransformation.maxLength(3).then {
                        if (!asCharSequence().all { it.isDigit() }) revertAllChanges()
                    },
                    textStyle = TextStyle(fontFamily = mono, color = ASSUMED, fontSize = 13.sp), cursorBrush = SolidColor(SELECTED),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    onKeyboardAction = { submit() },
                    modifier = Modifier.width(48.dp).focusRequester(focus)
                        // focus moved elsewhere (command line, side panel): close
                        .onFocusChanged { f -> if (!f.isFocused && wasFocused) quick = null; wasFocused = f.isFocused }
                        .onPreviewKeyEvent {
                        when {
                            it.type != KeyEventType.KeyDown -> false
                            it.key == Key.Enter -> { submit(); true }
                            it.key == Key.Escape -> { quick = null; true }
                            else -> false
                        }
                    },
                )
            }
        }
    }
}

private fun colour(p: PlaneDto, selected: String?, conflicted: Set<String>, blink: Boolean): Color = when {
    p.cs in conflicted -> if (blink) STCA else STCA.copy(alpha = 0.35f)
    p.ai -> UNCONCERNED.copy(alpha = 0.55f)
    p.emergency != null -> EMERGENCY
    p.cs == selected -> SELECTED
    p.phase == "HANDED_OFF" -> UNCONCERNED
    else -> ASSUMED
}

private fun DrawScope.triangle(p: Offset, c: Color) {
    val path = Path().apply { moveTo(p.x, p.y - 3.5f); lineTo(p.x - 3.5f, p.y + 2.5f); lineTo(p.x + 3.5f, p.y + 2.5f); close() }
    drawPath(path, c, style = Stroke(1f))
}

private fun DrawScope.drawTarget(
    p: PlaneDto, measurer: TextMeasurer, mono: FontFamily, toScreen: (Double, Double) -> Offset,
    vectorMin: Int, trail: List<Pair<Double, Double>>?, blockIdx: Int, colour: Color, hits: MutableList<BlockHit>,
) {
    val c = toScreen(p.x, p.y)
    // history dots (last 5)
    trail?.takeLast(6)?.dropLast(1)?.forEachIndexed { i, (x, y) -> drawCircle(colour.copy(alpha = 0.25f + 0.1f * i), 1.5f, toScreen(x, y)) }
    // speed vector: where it will be in N minutes along its track
    val nm = p.gs / 60 * vectorMin
    drawLine(colour, c, toScreen(p.x + sin(p.hdg * PI / 180) * nm, p.y + cos(p.hdg * PI / 180) * nm), 1f)
    // position symbol
    drawRect(colour, Offset(c.x - 3f, c.y - 3f), Size(6f, 6f), style = Stroke(1.4f))

    // data block, 3 lines:  callsign [emergency] / level trend cleared-level [heading if vectored] / GS(tens) type runway
    val style = TextStyle(fontFamily = mono, fontSize = 11.sp, color = colour)
    val dim = style.copy(color = colour.copy(alpha = 0.75f))
    val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
    val level = "%03d%s%03d".fmt((p.alt / 100).roundToInt(), trend, (p.cmdAlt / 100).roundToInt())
    val vectored = p.phase == "VECTORED" || p.phase == "GO_AROUND"
    val heading = if (vectored) " H%03d".fmt(p.cmdHdg.roundToInt().let { if (it == 0) 360 else it }) else ""
    val speed = "%02d".fmt((p.gs / 10).roundToInt())
    val rest = " ${p.type}${p.rwy?.let { " $it" } ?: ""}"
    // measured, so line spacing follows real font metrics at any devicePixelRatio
    val m1 = measurer.measure(p.cs + (p.emergency?.let { " $it" } ?: ""), style)
    val mLevel = measurer.measure(level, style)
    val mHdg = measurer.measure(heading.ifEmpty { " H---" }, if (vectored) style else dim.copy(color = colour.copy(alpha = 0.3f)))
    val mSpeed = measurer.measure(speed, style)
    val mRest = measurer.measure(rest, dim)
    val gap = 2.dp.toPx()
    val h1 = m1.size.height.toFloat(); val h2 = mLevel.size.height.toFloat(); val h3 = mSpeed.size.height.toFloat()
    val w = maxOf(m1.size.width, mLevel.size.width + mHdg.size.width, mSpeed.size.width + mRest.size.width).toFloat()
    val h = h1 + h2 + h3 + 2 * gap
    val pad = 3.dp.toPx()
    val dir = BLOCK_DIRS[blockIdx]
    val anchor = c + dir * 34.dp.toPx()
    val topLeft = Offset(if (dir.x < -0.3f) anchor.x - w else if (dir.x > 0.3f) anchor.x else anchor.x - w / 2,
        if (dir.y < -0.3f) anchor.y - h else if (dir.y > 0.3f) anchor.y else anchor.y - h / 2)
    drawLine(colour.copy(alpha = 0.7f), c + dir * 5f, anchor, 1f)
    drawRect(Color(0xCC111A23), topLeft - Offset(pad, pad), Size(w + 2 * pad, h + 2 * pad))
    val y2 = topLeft.y + h1 + gap; val y3 = y2 + h2 + gap
    drawText(m1, topLeft = topLeft)
    drawText(mLevel, topLeft = Offset(topLeft.x, y2))
    drawText(mHdg, topLeft = Offset(topLeft.x + mLevel.size.width, y2))
    drawText(mSpeed, topLeft = Offset(topLeft.x, y3))
    drawText(mRest, topLeft = Offset(topLeft.x + mSpeed.size.width, y3))
    hits += BlockHit(
        p.cs, Rect(topLeft - Offset(pad, pad), Size(w + 2 * pad, h + 2 * pad)),
        mapOf(
            Field.LEVEL to Rect(Offset(topLeft.x, y2), Size(mLevel.size.width.toFloat(), h2)),
            Field.HEADING to Rect(Offset(topLeft.x + mLevel.size.width, y2), Size(mHdg.size.width.toFloat(), h2)),
            Field.SPEED to Rect(Offset(topLeft.x, y3), Size(mSpeed.size.width.toFloat(), h3)),
        ),
    )
}
