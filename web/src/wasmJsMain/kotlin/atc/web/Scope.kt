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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
private val STAR = Color(0xFF34465A)
private val ASSUMED = Color(0xFFE8F4EC)
private val UNCONCERNED = Color(0xFF8A9AAB)
private val SELECTED = Color(0xFF6FE3FF)
private val STCA = Color(0xFFFF4040)
private val EMERGENCY = Color(0xFFFFA040)
private val TOOL = Color(0xFFFFE066)
private val INFO = Color(0xFFB0C0D0)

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
    val blockPos = remember { mutableStateMapOf<String, Int>() } // cs → index into BLOCK_DIRS
    var tool by remember { mutableStateOf<Pair<Offset, Offset>?>(null) } // range/bearing line, NM
    var quick by remember { mutableStateOf<Pair<String, Field>?>(null) }
    var quickAt by remember { mutableStateOf(Offset.Zero) }
    var blink by remember { mutableStateOf(false) }
    var clock by remember { mutableStateOf(utcClock()) }
    val hits = remember { mutableListOf<BlockHit>() }
    val planes by rememberUpdatedState(store.state.planes)

    LaunchedEffect(Unit) { while (true) { delay(500); blink = !blink; clock = utcClock() } }

    fun toScreen(x: Double, y: Double) = Offset(size.width / 2 + ((x - pan.x) * scale).toFloat(), size.height / 2 - ((y - pan.y) * scale).toFloat())
    fun toWorld(o: Offset) = Offset(pan.x + (o.x - size.width / 2) / scale, pan.y - (o.y - size.height / 2) / scale)

    Box(modifier.background(MAP_BG).onSizeChanged { size = Size(it.width.toFloat(), it.height.toFloat()) }) {
        // ---- static video map, cached: rebuilt only when the view or the map changes ----
        val static = store.static
        Box(Modifier.fillMaxSize().drawWithCache {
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
                // range rings every 10 NM; the 60 NM ring is the approach sector boundary
                val c = toScreen(0.0, 0.0)
                for (r in 10..60 step 10) drawCircle(MAP_LINE, r * scale, c, style = Stroke(if (r == 60) 1.6f else 0.6f,
                    pathEffect = if (r == 60) PathEffect.dashPathEffect(floatArrayOf(12f, 6f)) else null))
                drawPath(stars, STAR, style = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 5f))))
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
                        drawText(measurer, r.id, toScreen(r.x - ux * 0.8, r.y - uy * 0.8) + Offset(5f, 2f), label.copy(color = RWY))
                    }
                }
                static?.fixes?.forEach { f ->
                    val o = toScreen(f.x, f.y)
                    triangle(o, FIX)
                    drawText(measurer, f.name, o + Offset(5f, -13f), label)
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
                            when {
                                // drag a data block: snap to the nearest of the 8 positions
                                hit != null && moved -> planes.firstOrNull { it.cs == hit.cs }?.let { p ->
                                    val dir = last - toScreen(p.x, p.y)
                                    val n = dir / max(dir.getDistance(), 1f)
                                    blockPos[p.cs] = BLOCK_DIRS.indices.maxBy { BLOCK_DIRS[it].x * n.x + BLOCK_DIRS[it].y * n.y }
                                }
                                hit != null && field != null -> { store.selected = hit.cs; quick = hit.cs to field; quickAt = pos }
                                hit != null -> store.selected = hit.cs
                                !moved -> {
                                    tool = null
                                    val near = planes.minByOrNull { (toScreen(it.x, it.y) - pos).getDistance() }
                                    if (near != null && (toScreen(near.x, near.y) - pos).getDistance() < 14f) store.selected = near.cs
                                }
                            }
                        }
                    }
                }
        ) {
            hits.clear()
            val conflicted = store.state.conflicts.flatten().toSet()
            for (p in planes) drawTarget(p, measurer, mono, ::toScreen, vectorMin, store.trails[p.cs],
                blockPos[p.cs] ?: 1, colour(p, store.selected, conflicted, blink), hits)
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
            Text("QNH ${s.qnh}  WIND %03d/%02d".fmt(s.windFrom.let { if (it == 0) 360 else it }, s.windKt), color = INFO, fontSize = 12.sp)
            Text("RWY 32L 32R  ATIS ${s.info.ifEmpty { "-" }}  SIM ${s.speed}x", color = INFO, fontSize = 12.sp)
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("VECTOR", color = UNCONCERNED, fontSize = 11.sp)
                for (m in 1..3) Text("${m}′", color = if (vectorMin == m) SELECTED else UNCONCERNED, fontSize = 11.sp,
                    modifier = Modifier.border(1.dp, if (vectorMin == m) SELECTED else MAP_LINE).clickable { vectorMin = m }.padding(horizontal = 5.dp))
            }
            Text("right-drag or shift-drag: range/bearing", color = MAP_LINE, fontSize = 10.sp)
        }

        // ---- quick input from a data-block field ----
        quick?.let { (cs, field) ->
            var text by remember(cs, field) { mutableStateOf("") }
            val focus = remember(cs, field) { FocusRequester() }
            LaunchedEffect(cs, field) { focus.requestFocus() }
            fun submit() { quickCommand(field, text)?.let { store.commandFor(cs, it) }; quick = null }
            Row(
                Modifier.offset { IntOffset(quickAt.x.roundToInt() + 8, quickAt.y.roundToInt() + 8) }
                    .background(Color(0xFF0F161E)).border(1.dp, SELECTED).padding(6.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text("$cs ${field.name.lowercase()} ", color = SELECTED, fontSize = 12.sp)
                BasicTextField(
                    value = text, onValueChange = { v -> text = v.filter { it.isDigit() }.take(3) }, singleLine = true,
                    textStyle = TextStyle(fontFamily = mono, color = ASSUMED, fontSize = 13.sp), cursorBrush = SolidColor(SELECTED),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.width(48.dp).focusRequester(focus).onPreviewKeyEvent {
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

    // data block: callsign / level trend cleared-level heading / GS type runway
    val style = TextStyle(fontFamily = mono, fontSize = 11.sp, color = colour)
    val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
    val l1 = p.cs + (p.emergency?.let { " $it" } ?: "")
    val level = "%03d%s%03d".fmt((p.alt / 100).roundToInt(), trend, (p.cmdAlt / 100).roundToInt())
    val heading = "H%03d".fmt(p.cmdHdg.roundToInt().let { if (it == 0) 360 else it })
    val speed = "%02d".fmt((p.gs / 10).roundToInt())
    val rest = " ${p.type}${p.rwy?.let { " $it" } ?: ""}"
    val lineH = 13f
    val w = listOf(measurer.measure(l1, style).size.width, measurer.measure("$level $heading", style).size.width,
        measurer.measure(speed + rest, style).size.width).max().toFloat()
    val h = lineH * 3
    val dir = BLOCK_DIRS[blockIdx]
    val anchor = c + dir * 34f
    // place the block so it grows away from the target
    val topLeft = Offset(if (dir.x < -0.3f) anchor.x - w else if (dir.x > 0.3f) anchor.x else anchor.x - w / 2,
        if (dir.y < -0.3f) anchor.y - h else if (dir.y > 0.3f) anchor.y else anchor.y - h / 2)
    drawLine(colour.copy(alpha = 0.7f), c + dir * 5f, anchor, 1f)
    drawText(measurer, l1, topLeft, style)
    drawText(measurer, level, topLeft + Offset(0f, lineH), style)
    val lw = measurer.measure("$level ", style).size.width.toFloat()
    drawText(measurer, heading, topLeft + Offset(lw, lineH), style)
    drawText(measurer, speed, topLeft + Offset(0f, 2 * lineH), style)
    val sw = measurer.measure(speed, style).size.width.toFloat()
    drawText(measurer, rest, topLeft + Offset(sw, 2 * lineH), style.copy(color = colour.copy(alpha = 0.8f)))
    val hw = measurer.measure(heading, style).size.width.toFloat()
    hits += BlockHit(
        p.cs, Rect(topLeft, Size(w, h)),
        mapOf(
            Field.LEVEL to Rect(topLeft + Offset(0f, lineH), Size(lw, lineH)),
            Field.HEADING to Rect(topLeft + Offset(lw, lineH), Size(hw, lineH)),
            Field.SPEED to Rect(topLeft + Offset(0f, 2 * lineH), Size(sw, lineH)),
        ),
    )
}
