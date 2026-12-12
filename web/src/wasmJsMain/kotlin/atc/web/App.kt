@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.ComposeViewport
import atc.protocol.PlaneDto
import atc.protocol.RadioMsg
import atc.web.res.Res
import atc.web.res.plex_mono_medium
import atc.web.res.plex_mono_regular
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.math.*
import org.jetbrains.compose.resources.Font

private val BG = Color(0xFF03100A)
private val PANEL = Color(0xFF061810)
private val DIM = Color(0xFF1D4A32)
private val GREEN = Color(0xFF7DFFB0)
private val MID = Color(0xFF3FBF7F)
private val SEL = Color(0xFFFFF27A)
private val ALERT = Color(0xFFFF5C5C)
private val EMERG = Color(0xFFFFA040)
private val ATC = Color(0xFF7FC8FF)

fun main() {
    removeBoot()
    ComposeViewport { App() }
}

@Composable
fun App() {
    val scope = rememberCoroutineScope()
    val store = remember { Store(scope) }
    LaunchedEffect(Unit) { store.connect() }
    val mono = FontFamily(Font(Res.font.plex_mono_regular, FontWeight.Normal), Font(Res.font.plex_mono_medium, FontWeight.Medium))
    MaterialTheme(colorScheme = darkColorScheme(primary = MID, surface = PANEL, background = BG)) {
        ProvideTextStyle(TextStyle(fontFamily = mono, color = GREEN, fontSize = 13.sp)) {
            Row(Modifier.fillMaxSize().background(BG)) {
                Radar(store, mono, Modifier.weight(1f).fillMaxHeight())
                SidePanel(store, Modifier.width(420.dp).fillMaxHeight().background(PANEL))
            }
        }
    }
}

// ---------------- radar ----------------

@Composable
private fun Radar(store: Store, mono: FontFamily, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    var scale by remember { mutableStateOf(9f) } // px per NM
    var pan by remember { mutableStateOf(Offset.Zero) } // NM, centre of view
    val planes = store.state.planes
    val currentPlanes by rememberUpdatedState(planes)
    var canvasSize by remember { mutableStateOf(Offset.Zero) }

    fun toScreen(x: Double, y: Double) = Offset(
        canvasSize.x / 2 + ((x - pan.x) * scale).toFloat(),
        canvasSize.y / 2 - ((y - pan.y) * scale).toFloat(),
    )

    Canvas(
        modifier
            .background(BG)
            .pointerInput(Unit) { detectDragGestures { _, d -> pan = Offset(pan.x - d.x / scale, pan.y + d.y / scale) } }
            .pointerInput(Unit) {
                detectTapGestures { tap ->
                    val hit = currentPlanes.minByOrNull { (toScreen(it.x, it.y) - tap).getDistance() }
                    store.selected = hit?.takeIf { (toScreen(it.x, it.y) - tap).getDistance() < 24 }?.cs ?: store.selected
                }
            }
            .onPointerEvent(PointerEventType.Scroll) { e ->
                val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                scale = (scale * if (dy > 0) 0.88f else 1.12f).coerceIn(2f, 60f)
            }
    ) {
        canvasSize = Offset(size.width, size.height)
        val st = store.static
        val label = TextStyle(fontFamily = mono, fontSize = 11.sp, color = MID)

        // range rings every 10 NM, sector boundary
        for (r in 10..60 step 10) drawCircle(DIM, radius = r * scale, center = toScreen(0.0, 0.0), style = Stroke(if (r == 60) 2f else 1f))
        if (st != null) {
            // STAR routes
            val fixes = st.fixes.associateBy { it.name }
            for (s in st.stars) s.legs.mapNotNull { fixes[it] }.zipWithNext().forEach { (a, b) ->
                drawLine(DIM.copy(alpha = 0.7f), toScreen(a.x, a.y), toScreen(b.x, b.y), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 6f)))
            }
            // runways and extended centrelines
            for (r in st.runways) {
                val ux = sin(r.course * PI / 180); val uy = cos(r.course * PI / 180)
                drawLine(if (r.active) GREEN else MID, toScreen(r.x, r.y), toScreen(r.x + ux * 2.2, r.y + uy * 2.2), 3f)
                if (r.active) {
                    drawLine(MID.copy(alpha = 0.6f), toScreen(r.x, r.y), toScreen(r.x - ux * 18, r.y - uy * 18), 1f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
                    for (nm in listOf(5, 10, 15)) {
                        val c = toScreen(r.x - ux * nm, r.y - uy * nm)
                        val px = (uy * 4).toFloat(); val py = (ux * 4).toFloat()
                        drawLine(MID, Offset(c.x - px, c.y - py), Offset(c.x + px, c.y + py), 1f)
                    }
                    drawText(measurer, r.id, toScreen(r.x - ux * 1.2, r.y - uy * 1.2) + Offset(6f, 0f), label)
                }
            }
            // fixes
            for (f in st.fixes) {
                val p = toScreen(f.x, f.y)
                drawTriangle(p, if (f.entry) MID else DIM)
                drawText(measurer, f.name, p + Offset(6f, -14f), label.copy(color = if (f.entry) MID else DIM, fontSize = 10.sp))
            }
        }
        // aircraft
        val conflicted = store.state.conflicts.flatten().toSet()
        for (p in planes) {
            val colour = when {
                p.cs in conflicted -> ALERT
                p.emergency != null -> EMERG
                p.cs == store.selected -> SEL
                else -> GREEN
            }
            store.trails[p.cs]?.forEachIndexed { i, (x, y) ->
                drawCircle(colour.copy(alpha = 0.15f + 0.05f * i), 1.6f, toScreen(x, y))
            }
            val c = toScreen(p.x, p.y)
            // one-minute prediction vector
            val nm = p.gs / 60
            drawLine(colour.copy(alpha = 0.7f), c, toScreen(p.x + sin(p.hdg * PI / 180) * nm, p.y + cos(p.hdg * PI / 180) * nm), 1f)
            drawRect(colour, Offset(c.x - 4f, c.y - 4f), androidx.compose.ui.geometry.Size(8f, 8f), style = Stroke(1.5f))
            if (p.cs in conflicted) drawCircle(ALERT, 3f * scale / 2, c, style = Stroke(1f))
            val trend = when { p.vs > 100 -> "↑"; p.vs < -100 -> "↓"; else -> " " }
            val block = "${p.cs}${if (p.emergency != null) " " + p.emergency else ""}\n" +
                "%03d%s %02d\n%s %s".fmt((p.alt / 100).roundToInt(), trend, (p.gs / 10).roundToInt(), p.type, p.label)
            drawLine(colour.copy(alpha = 0.6f), c, c + Offset(14f, -14f), 1f)
            drawText(measurer, block, c + Offset(16f, -40f), TextStyle(fontFamily = mono, fontSize = 11.sp, color = colour, lineHeight = 13.sp))
        }
        // scale bar
        drawLine(MID, Offset(16f, size.height - 18f), Offset(16f + 10 * scale, size.height - 18f), 2f)
        drawText(measurer, "10 NM", Offset(18f, size.height - 36f), label)
    }
}

private fun DrawScope.drawTriangle(p: Offset, c: Color) {
    drawLine(c, Offset(p.x, p.y - 4f), Offset(p.x - 4f, p.y + 3f), 1f)
    drawLine(c, Offset(p.x - 4f, p.y + 3f), Offset(p.x + 4f, p.y + 3f), 1f)
    drawLine(c, Offset(p.x + 4f, p.y + 3f), Offset(p.x, p.y - 4f), 1f)
}

/** Minimal %d / %0Nd / %s formatter (String.format is JVM-only). */
private fun String.fmt(vararg args: Any): String {
    var i = 0
    return Regex("%(-?)(0?)(\\d*)([ds])").replace(this) { m ->
        val v = args[i++].toString()
        val w = m.groupValues[3].toIntOrNull() ?: 0
        when {
            m.groupValues[1] == "-" -> v.padEnd(w)
            m.groupValues[2] == "0" -> v.padStart(w, '0')
            else -> v.padStart(w)
        }
    }
}

// ---------------- side panel ----------------

@Composable
private fun SidePanel(store: Store, modifier: Modifier) {
    val s = store.state
    Column(modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // header
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("KUL APP", fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(if (store.connected) "●" else "○ offline", color = if (store.connected) MID else ALERT)
            Spacer(Modifier.weight(1f))
            Text("SCORE ${s.score}", fontWeight = FontWeight.Medium)
        }
        Text("T+%02d:%02d  WIND %03d/%02d  INFO %s  LANDED %d".fmt(
            (s.time / 60).toInt(), (s.time % 60).toInt(), s.windFrom.let { if (it == 0) 360 else it }, s.windKt, s.info.ifEmpty { "-" }, s.landed), color = MID)
        // controls
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (s.running) SmallButton("STOP", ALERT) { store.stop() } else SmallButton("START", MID) { store.start() }
            for (v in listOf(1, 2, 4)) SmallButton("${v}x", if (s.speed == v) SEL else DIM) { store.speed(v) }
            Spacer(Modifier.weight(1f))
            Text("logout", color = DIM, modifier = Modifier.clickable { navigate("/logout") }.padding(4.dp))
        }
        // alerts
        s.gameOver?.let { Text("$it — GAME OVER", color = ALERT, fontWeight = FontWeight.Medium) }
        if (s.conflicts.isNotEmpty()) Text("⚠ CONFLICT " + s.conflicts.joinToString { it.joinToString("/") }, color = ALERT)
        s.runwayBusy.forEach { (id, t) -> Text("RWY $id occupied ${t.roundToInt()} s", color = EMERG) }
        s.planes.filter { it.emergency != null }.forEach { Text("${it.emergency} ${it.cs}", color = EMERG) }
        store.error?.let { Text("! $it", color = ALERT) }

        // flight strips
        Text("STRIPS", color = DIM, fontSize = 11.sp)
        LazyColumn(Modifier.heightIn(max = 220.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(s.planes.sortedBy { hypot(it.x, it.y) }, key = { it.cs }) { p -> Strip(p, p.cs == store.selected) { store.selected = if (store.selected == p.cs) null else p.cs } }
        }

        // radio log
        Text("RADIO", color = DIM, fontSize = 11.sp)
        val log = store.radio
        val listState = rememberLazyListState()
        LaunchedEffect(log.size) { if (log.isNotEmpty()) listState.animateScrollToItem(log.lastIndex) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(log) { m -> RadioLine(m, m.cs != null && m.cs == store.selected) { m.cs?.let { store.selected = it } } }
        }

        // command input
        var text by remember { mutableStateOf("") }
        fun send() { store.command(text); text = "" }
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            label = { Text(store.selected?.let { "→ $it" } ?: "→ callsign + instruction") },
            placeholder = { Text("H270 A50 S210 · ILS 32L · descend four thousand feet", color = DIM) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            modifier = Modifier.fillMaxWidth().onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Enter) { send(); true } else false
            },
        )
    }
}

private fun navigate(url: String): Unit = js("location.href = url")
private fun removeBoot(): Unit = js("{ var b = document.getElementById('boot'); if (b) b.remove(); }")

@Composable
private fun SmallButton(label: String, colour: Color, onClick: () -> Unit) {
    Box(Modifier.border(1.dp, colour, MaterialTheme.shapes.small).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp)) {
        Text(label, color = colour)
    }
}

@Composable
private fun Strip(p: PlaneDto, selected: Boolean, onClick: () -> Unit) {
    val colour = if (p.emergency != null) EMERG else if (selected) SEL else GREEN
    Column(
        Modifier.fillMaxWidth().border(1.dp, if (selected) SEL else DIM).background(if (selected) Color(0xFF0E2A1C) else Color.Transparent)
            .clickable(onClick = onClick).padding(6.dp)
    ) {
        Text("%-7s %-4s %s  %s".fmt(p.cs, p.type, if (p.heavy) "H" else "M", p.origin), color = colour, fontWeight = FontWeight.Medium)
        Text("%s  ALT %05d → %05d  HDG %03d → %03d  IAS %03d".fmt(
            p.label, p.alt.roundToInt(), p.cmdAlt.roundToInt(), p.hdg.roundToInt(), p.cmdHdg.roundToInt(), p.ias.roundToInt()),
            color = MID, fontSize = 11.sp)
        Text("${p.star}${p.rwy?.let { "  RWY $it" } ?: ""}  ${p.phase}", color = DIM, fontSize = 11.sp)
    }
}

@Composable
private fun RadioLine(m: RadioMsg, highlight: Boolean, onClick: () -> Unit) {
    val colour = when (m.from) {
        "atc" -> ATC
        "pilot" -> GREEN
        "emergency" -> EMERG
        "alert" -> ALERT
        else -> MID
    }
    val t = m.t.toInt()
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = DIM)) { append("%02d:%02d ".fmt(t / 60, t % 60)) }
            withStyle(SpanStyle(color = colour)) { append(m.text) }
        },
        fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth().background(if (highlight) Color(0xFF0E2A1C) else Color.Transparent).clickable(onClick = onClick),
    )
}
