package atc.web

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val G_BG = Color(0xFF161E26)
private val G_APRON = Color(0xFF222D38)
private val G_TERMINAL = Color(0xFF34404D)
private val G_TAXI = Color(0xFF5A6B4A)
private val G_RWY = Color(0xFF8A96A3)
private val G_STAND = Color(0xFF4A5868)
private val G_AC = Color(0xFFE8F0F8)
private val G_TAXIING = Color(0xFF7CFFB2)
private val G_DEP = Color(0xFF7CC8FF)
private val DEPARTURE_STAGES = setOf("STAND", "TAXI_OUT", "HOLDING", "LINEUP", "TAKEOFF")
private val G_TEXT = Color(0xFFB0C0D0)

/** Airport ground view: taxiways, aprons, stands and the aircraft taxiing in, fitted to the airport. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun GroundView(store: Store, mono: FontFamily, modifier: Modifier) {
    val map = store.static?.ground
    val measurer = rememberTextMeasurer()
    var zoom by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.background(G_BG)) {
        if (map == null) { Text("No ground data", color = G_TEXT, modifier = Modifier.align(Alignment.Center)); return@Box }
        val xs = map.taxiways.flatMap { listOf(it[0], it[2]) }; val ys = map.taxiways.flatMap { listOf(it[1], it[3]) }
        val cx = (xs.min() + xs.max()) / 2; val cy = (ys.min() + ys.max()) / 2
        val span = maxOf(xs.max() - xs.min(), ys.max() - ys.min())
        Canvas(Modifier.fillMaxSize()
            .onPointerEvent(PointerEventType.Scroll) { e -> zoom = (zoom * if (e.changes.first().scrollDelta.y > 0) 0.85f else 1.18f).coerceIn(0.5f, 12f) }
            .pointerInput(Unit) { detectDragGestures { _, d -> pan += d } }) {
            val k = (minOf(size.width, size.height) / span * 0.95 * zoom).toFloat()
            fun o(x: Double, y: Double) = Offset(size.width / 2 + pan.x + ((x - cx) * k).toFloat(), size.height / 2 + pan.y - ((y - cy) * k).toFloat())
            fun poly(pts: List<List<Double>>) = Path().apply { pts.forEachIndexed { i, p -> val q = o(p[0], p[1]); if (i == 0) moveTo(q.x, q.y) else lineTo(q.x, q.y) }; close() }
            for (a in map.aprons) drawPath(poly(a), G_APRON)
            for (t in map.terminals) drawPath(poly(t), G_TERMINAL)
            for (r in map.runways) for (i in 1 until r.size) drawLine(G_RWY, o(r[i - 1][0], r[i - 1][1]), o(r[i][0], r[i][1]), strokeWidth = maxOf(3f, 0.03f * k))
            for (t in map.taxiways) drawLine(G_TAXI, o(t[0], t[1]), o(t[2], t[3]), strokeWidth = 1.2f)
            val small = TextStyle(color = G_STAND, fontSize = 8.sp, fontFamily = mono)
            for (s in map.stands) {
                val q = o(s.x, s.y); drawCircle(G_STAND, 2f, q)
                if (zoom >= 2.5f) drawText(measurer, s.ref, q + Offset(3f, -5f), small)
            }
            val label = TextStyle(color = G_TEXT, fontSize = 10.sp, fontFamily = mono)
            for (a in store.state.ground) {
                val q = o(a.x, a.y)
                val h = a.hdg * PI / 180
                fun pt(d: Float, ang: Double) = q + Offset((sin(h + ang) * d).toFloat(), (-cos(h + ang) * d).toFloat())
                val tri = Path().apply { val p0 = pt(7f, 0.0); val p1 = pt(5f, 2.5); val p2 = pt(5f, -2.5); moveTo(p0.x, p0.y); lineTo(p1.x, p1.y); lineTo(p2.x, p2.y); close() }
                val out = a.stage in DEPARTURE_STAGES
                val c = when { a.stage == "PARKED" -> G_STAND; a.stage == "TAXI_IN" -> G_TAXIING; out -> G_DEP; else -> G_AC }
                drawPath(tri, c)
                val tag = when { a.stage == "PARKED" -> "PRK${a.stand}"; a.stage == "HOLDING" -> "HLD${a.stand}"; out -> "→RWY${a.stand}"; else -> "→${a.stand}" }
                drawText(measurer, "${a.cs} $tag", q + Offset(8f, -6f), label.copy(color = c))
            }
        }
        Text("GROUND · scroll to zoom, drag to pan · layout © OpenStreetMap contributors (ODbL)", color = G_TEXT, fontSize = 10.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp))
    }
}
