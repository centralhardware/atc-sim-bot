@file:OptIn(ExperimentalComposeUiApi::class, ExperimentalWasmJsInterop::class)

package atc.web

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.onSizeChanged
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.ComposeViewport
import atc.SIM_VERSION
import atc.protocol.PlaneDto
import atc.protocol.RadioMsg
import atc.protocol.ScoreEventDto
import atc.protocol.SummaryMsg
import atc.protocol.TowerDto
import androidx.compose.ui.Alignment
import atc.web.res.Res
import atc.web.res.plex_mono_medium
import atc.web.res.plex_mono_regular
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.math.*
import org.jetbrains.compose.resources.Font

private const val AIRPORTS_PER_ROW = 3
private val BG = Color(0xFF03100A)
private val PANEL = Color(0xFF061810)
private val DIM = Color(0xFF1D4A32)
private val GREEN = Color(0xFF7DFFB0)
private val MID = Color(0xFF3FBF7F)
private val SEL = Color(0xFFFFF27A)
private val ALERT = Color(0xFFFF5C5C)
private val EMERG = Color(0xFFFFA040)
private val ATC = Color(0xFF7FC8FF)
private val TOWER = Color(0xFFD7A6FF)

fun main() {
    removeBoot()
    ComposeViewport { App() }
}

@Composable
fun App() {
    val scope = rememberCoroutineScope()
    val store = remember { Store(scope) }
    LaunchedEffect(Unit) { store.connect() }
    // Esc toggles pause; hiding the tab pauses
    LaunchedEffect(Unit) { onHotkey { key -> if (key == "hidden") store.pause() else if (store.state.running) store.togglePause() } }
    val mono = FontFamily(Font(Res.font.plex_mono_regular, FontWeight.Normal), Font(Res.font.plex_mono_medium, FontWeight.Medium))
    MaterialTheme(colorScheme = darkColorScheme(primary = MID, surface = PANEL, background = BG)) {
        ProvideTextStyle(TextStyle(fontFamily = mono, color = GREEN, fontSize = 13.sp)) {
            Row(Modifier.fillMaxSize().background(BG)) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (store.groundView) GroundView(store, mono, Modifier.fillMaxSize()) else Scope(store, mono, Modifier.fillMaxSize())
                    if (store.showHelp) HelpPage(store, Modifier.fillMaxSize())
                    store.summary?.let { SummaryCard(it, store.previousBest, Modifier.align(Alignment.Center), onReplay = { seed -> store.start(it.scenario, seed) }) { store.summary = null } }
                }
                SidePanel(store, Modifier.width(420.dp).fillMaxHeight().background(PANEL))
            }
        }
    }
}

/** Minimal %d / %0Nd / %s formatter (String.format is JVM-only). */
internal fun String.fmt(vararg args: Any): String {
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
    if (!s.running && store.viewer == null) return Picker(store, modifier)
    Column(modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // header
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("${store.static?.iata.orEmpty()} ${if (store.departures) "DEP" else "APP"}", fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Text(if (store.connected) "●" else "○ offline", color = if (store.connected) MID else ALERT)
            if (store.historyNotSaving) Text("HISTORY NOT SAVING" + (if (store.unsavedUploads > 0) " · ${store.unsavedUploads} queued" else ""), color = ALERT, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            Text("SCORE ${s.score}", fontWeight = FontWeight.Medium)
        }
        Text("T+%02d:%02d  WIND %03d/%02d  INFO %s  LANDED %d".fmt(
            (s.time / 60).toInt(), (s.time % 60).toInt(), s.windFrom.let { if (it == 0) 360 else it }, s.windKt, s.info.ifEmpty { "-" }, s.landed), color = MID)
        // controls
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (s.running) SmallButton("STOP", ALERT) { store.stop() }
            if (s.running) SmallButton(if (s.paused) "RESUME" else "PAUSE", if (s.paused) ALERT else MID) { store.togglePause() }
            var voiceOn by remember { mutableStateOf(Voice.enabled) }
            SmallButton(if (voiceOn) "VOICE ON" else "VOICE OFF", if (voiceOn) MID else DIM) { store.setVoice(!Voice.enabled); voiceOn = Voice.enabled }
            for (v in listOf(1, 2, 4)) SmallButton("${v}x", if (s.speed == v) SEL else DIM) { store.speed(v) }
            SmallButton("GND", if (store.groundView) SEL else DIM) { store.groundView = !store.groundView }
            SmallButton("WX", if (store.showWx) SEL else DIM) { store.toggleWx() }
            SmallButton("HELP", if (store.showHelp) SEL else DIM) { store.showHelp = !store.showHelp }

        }
        s.live?.takeIf { s.running }?.let { Text(it, color = if (it.endsWith("ok")) GREEN else ALERT, fontWeight = FontWeight.Medium) }
        s.timeLeftS?.takeIf { s.running }?.let { Text("TIME LEFT %d:%02d".fmt((it / 60).toInt(), (it % 60).toInt()), color = if (it < 120) EMERG else MID) }
        // scenario picker: replaces the plain Start
        store.viewer?.let { ViewerControls(store, it) }
        // alerts
        s.gameOver?.let { Text("$it — GAME OVER", color = ALERT, fontWeight = FontWeight.Medium) }
        if (s.conflicts.isNotEmpty()) Text("⚠ CONFLICT " + s.conflicts.joinToString { it.joinToString("/") }, color = ALERT)
        s.runwayBusy.forEach { (id, t) -> Text("RWY $id occupied" + (if (t < 3600) " ${t.roundToInt()} s" else ""), color = EMERG) }
        s.planes.filter { it.emergency != null }.forEach { Text("${it.emergency} ${it.cs}", color = EMERG) }
        store.error?.let { Text("! $it", color = ALERT) }
        store.busy?.let { Text(it, color = MID) }
        if (store.newVersion) Text("Update available: the page reloads when this session ends", color = EMERG)

        // flight strips
        Text("STRIPS", color = DIM, fontSize = 11.sp)
        LazyColumn(Modifier.heightIn(max = 220.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(s.planes.filter { !it.ai }.sortedBy { hypot(it.x, it.y) }, key = { it.cs }) { p -> Strip(p, p.cs == store.selected) { store.selected = if (store.selected == p.cs) null else p.cs } }
            items(s.ground, key = { "g-" + it.cs }) { g ->
                Text("%-8s %-5s %s".fmt(g.cs, g.type, when (g.stage) {
                    "PARKED" -> "PARKED ${g.stand}"; "TAXI_IN" -> "TAXI → ${g.stand}"; "ROLLOUT" -> "ROLLOUT → ${g.stand}"
                    "STAND" -> "STAND → RWY ${g.stand}"; "TAXI_OUT" -> "TAXI → RWY ${g.stand}"; "HOLDING" -> "HOLDING SHORT ${g.stand}"
                    "LINEUP" -> "LINE UP ${g.stand}"; else -> "TAKE-OFF ${g.stand}"
                }),
                    color = DIM, fontSize = 11.sp)
            }
        }

        s.tower?.let { TowerPanel(store, it) }

        // radio log, or the score log
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("RADIO", color = if (!store.showScore) SEL else DIM, fontSize = 11.sp, modifier = Modifier.clickable { store.showScore = false })
            Text("SCORE ${s.score}", color = if (store.showScore) SEL else DIM, fontSize = 11.sp, modifier = Modifier.clickable { store.showScore = true })
        }
        if (store.showScore) ScoreLog(store, Modifier.weight(1f).fillMaxWidth()) else {
            val log = store.radio
            val listState = rememberLazyListState()
            LaunchedEffect(log.size) { if (log.isNotEmpty()) listState.animateScrollToItem(log.lastIndex) }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                items(log) { m -> RadioLine(m, m.cs != null && m.cs == store.selected) { m.cs?.let { store.selected = it } } }
            }
        }

        // command input: only while a session runs (not on the picker or in the history viewer)
        var text by remember { mutableStateOf("") }
        fun send() { store.command(text); text = "" }
        if (s.running && store.viewer == null) OutlinedTextField(
            value = text, onValueChange = { text = it },
            label = { Text(store.selected?.let { "→ $it" } ?: "→ callsign + instruction") },
            placeholder = { Text("H270 A50 S210 · ILS ${store.static?.runways?.firstOrNull { it.active }?.id ?: "32L"} · descend four thousand feet", color = DIM) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            modifier = Modifier.fillMaxWidth().onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Enter) { send(); true } else false
            },
        )
    }
}

/** Tower's side: departures holding with what they wait for, release answers, open gap requests, stop/resume. */
@Composable
private fun TowerPanel(store: Store, t: TowerDto) {
    val waiting = t.queue.filter { it.stage == "HOLDING" || it.stage == "LINEUP" || it.stage == "TAKEOFF" || it.release.isNotEmpty() }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("TOWER" + if (t.stopped) "  DEPARTURES STOPPED" else "", color = if (t.stopped) EMERG else TOWER, fontSize = 11.sp)
        Spacer(Modifier.weight(1f))
        SmallButton(if (t.stopped) "RESUME DEPS" else "STOP DEPS", if (t.stopped) EMERG else DIM) { store.command(if (t.stopped) "TWR RESUME" else "TWR STOP") }
    }
    for (d in waiting) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("%-8s %-3s %s".fmt(d.cs, d.rwy, when (d.stage) {
            "HOLDING" -> "HOLDING %d:%02d".fmt(d.waitS / 60, d.waitS % 60); "LINEUP" -> "LINE UP"; "TAKEOFF" -> "ROLLING"; else -> "TAXI"
        }), color = if (d.release == "REQUESTED") TOWER else MID, fontSize = 11.sp)
        when (d.release) {
            "REQUESTED" -> { SmallButton("REL", TOWER) { store.commandFor(d.cs, "REL") }; SmallButton("HOLD", DIM) { store.commandFor(d.cs, "NREL") } }
            "HELD" -> { Text("HELD", color = EMERG, fontSize = 11.sp); SmallButton("REL", TOWER) { store.commandFor(d.cs, "REL") } }
            "RELEASED" -> Text("RELEASED", color = MID, fontSize = 11.sp)
        }
    }
    for (g in t.gaps) Text("GAP %d NM on %s behind %s for %s".fmt(g.nm, g.rwy, g.after, g.dep), color = TOWER, fontSize = 11.sp)
}

private fun onHotkey(cb: (String) -> Unit): Unit = js("""{
    document.addEventListener('keydown', function (e) {
        // Esc only: Compose text fields aren't DOM inputs, so a Space hotkey can't tell when the user is typing
        if (e.key === 'Escape' && !e.isComposing && !e.repeat) cb(e.key);
    });
    document.addEventListener('visibilitychange', function () { if (document.hidden) cb('hidden'); });
}""")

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
        Text("${if (p.departure) "DEPARTURE" else p.approach ?: p.star}${p.rwy?.let { "  RWY $it" } ?: ""}  ${p.phase}", color = DIM, fontSize = 11.sp)
    }
}

@Composable
private fun RadioLine(m: RadioMsg, highlight: Boolean, onClick: () -> Unit) {
    val colour = when (m.from) {
        "atc" -> ATC
        "pilot" -> GREEN
        "emergency" -> EMERG
        "alert" -> ALERT
        "tower" -> TOWER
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

/** Every score change with the running total; a click selects the plane. */
@Composable
private fun ScoreLog(store: Store, modifier: Modifier) {
    val ev = store.scoreEvents
    val totals = remember(ev.size) { ev.runningFold(0) { acc, e -> acc + e.delta }.drop(1) }
    val listState = rememberLazyListState()
    LaunchedEffect(ev.size) { if (ev.isNotEmpty()) listState.animateScrollToItem(ev.lastIndex) }
    if (ev.isEmpty()) Text("No score changes yet.", color = DIM, fontSize = 11.sp, modifier = modifier)
    else LazyColumn(modifier, state = listState, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        items(ev.size) { i ->
            val e = ev[i]
            val sel = e.cs.any { it == store.selected }
            Row(Modifier.fillMaxWidth().background(if (sel) Color(0x22FFFFFF) else Color.Transparent).clickable {
                e.cs.firstOrNull()?.let { store.selected = it }
                // in a recording: jump to that moment
                if (store.viewer != null) store.seek(e.t)
            }) {
                Text("%02d:%02d ".fmt((e.t / 60).toInt(), (e.t % 60).toInt()), color = DIM, fontSize = 11.sp)
                Text((if (e.delta > 0) "+${e.delta}" else "−${-e.delta}").padStart(5) + " ", color = if (e.delta > 0) GREEN else ALERT, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Text(e.text, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text(" ${totals[i]}", color = DIM, fontSize = 11.sp)
            }
        }
    }
}

/** The main screen before a game: two tabs (SCENARIOS, HISTORY), the login line, and the data credits at the bottom. */
@Composable
private fun Picker(store: Store, modifier: Modifier) {
    var tab by remember { mutableStateOf(storedTab()) }
    Column(modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("${store.static?.iata.orEmpty()} APPROACH / DEPARTURE", fontWeight = FontWeight.Medium, fontSize = 15.sp)
            if (!store.connected) Text("○ offline", color = ALERT)
            Spacer(Modifier.weight(1f))
            SmallButton("HELP", if (store.showHelp) SEL else DIM) { store.showHelp = !store.showHelp }
            LoginRow(store)
        }
        if (store.historyNotSaving) Text("HISTORY NOT SAVING" + (if (store.unsavedUploads > 0) " · ${store.unsavedUploads} queued" else ""), color = ALERT, fontSize = 11.sp)
        Row(Modifier.fillMaxWidth().border(1.dp, SEL, MaterialTheme.shapes.small)) {
            for (t in listOf("SCENARIOS", "HISTORY")) {
                val on = tab == t
                Box(Modifier.weight(1f).background(if (on) SEL else Color.Transparent).clickable { tab = t; storeTab(t) }.padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center) {
                    Text(t, color = if (on) Color.Black else SEL, fontWeight = FontWeight.Medium)
                }
            }
        }
        // scrolls on its own: on a short screen (a phone) the list doesn't fit
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (tab == "HISTORY") HistoryList(store) else {
                val airports = store.static?.airports.orEmpty()
                if (airports.size > 1) {
                    Text("AIRPORT", color = DIM, fontSize = 11.sp)
                    Column(Modifier.fillMaxWidth().border(1.dp, SEL, MaterialTheme.shapes.small)) {
                        for (row in airports.chunked(AIRPORTS_PER_ROW)) Row(Modifier.fillMaxWidth()) {
                            for (a in row) {
                                val on = (store.pendingAirport ?: store.airport) == a.icao
                                Box(Modifier.weight(1f).background(if (on) SEL else Color.Transparent).clickable { store.chooseAirport(a.icao) }.padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center) {
                                    Text("${a.iata} · ${a.city}", color = if (on) Color.Black else SEL, fontWeight = FontWeight.Medium, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            repeat(AIRPORTS_PER_ROW - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
                // the controller position: its own row, a two-way segmented control
                Text("YOUR POSITION", color = DIM, fontSize = 11.sp)
                Row(Modifier.fillMaxWidth().border(1.dp, SEL, MaterialTheme.shapes.small)) {
                    for ((dep, label) in listOf(false to "APPROACH", true to "DEPARTURE")) {
                        val on = store.departures == dep
                        Box(Modifier.weight(1f).background(if (on) SEL else Color.Transparent).clickable { store.setPosition(dep) }.padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, color = if (on) Color.Black else SEL, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                Text("RUN", color = DIM, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.fillMaxWidth().border(1.dp, SEL, MaterialTheme.shapes.small)) {
                    for ((t, label) in listOf(true to "TIMED", false to "UNTIMED")) {
                        val on = store.timed == t
                        Box(Modifier.weight(1f).background(if (on) SEL else Color.Transparent).clickable { store.setTimedRun(t) }.padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, color = if (on) Color.Black else SEL, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                Text(if (store.timed) "Score run: each scenario's time limit applies and a best score is kept."
                    else "Runs until you stop it; scored, but no best is saved.", color = DIM, fontSize = 11.sp)
                Text(if (store.departures) "You work departures from takeoff to the SID end; Approach (AI) works the arrivals, shown dimmed."
                    else "You work arrivals from the STAR to tower; Departure (AI) works the departures, shown dimmed.", color = DIM, fontSize = 11.sp)
                Text("CHOOSE A SCENARIO", color = DIM, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                for (sc in store.static?.scenarios.orEmpty()) Column(
                    Modifier.fillMaxWidth().border(1.dp, MID).clickable { store.start(sc.id) }.padding(6.dp),
                ) {
                    if (sc.real) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallButton("RANDOMIZED", MID) { store.start(sc.id) }
                        SmallButton("EXACT REPLAY", DIM) { store.start(sc.id, 0L) }
                    }
                    Row {
                        Text(sc.name, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        bestScore(store.bestKey(sc.id))?.let { Text("best $it", color = DIM, fontSize = 11.sp) }
                        sc.timeLimitMin?.takeIf { store.timed }?.let { Text("  ${it.roundToInt()} min", color = DIM, fontSize = 11.sp) }
                    }
                    Text(sc.description, color = DIM, fontSize = 11.sp)
                }
            }
        }
        store.error?.let { Text("! $it", color = ALERT) }
        store.busy?.let { Text(it, color = MID) }
        if (store.newVersion) Text("Update available: the page reloads in a moment", color = EMERG)
        store.static?.credits?.takeIf { it.isNotEmpty() }?.let { Sources(it) }
    }
}

private fun storedTab(): String = js("localStorage.getItem('atc-tab') === 'HISTORY' ? 'HISTORY' : 'SCENARIOS'")
private fun storeTab(t: String): Unit = js("localStorage.setItem('atc-tab', t)")

/** Data attribution on the picker: one small line; a tap shows every source and the ODbL licence link. */
@Composable
private fun Sources(credits: List<String>) {
    var open by remember { mutableStateOf(false) }
    Text("Data: © OSM · adsb.lol · AWC · NE · AIP  " + if (open) "▴" else "SOURCES ▾", color = DIM, fontSize = 9.sp, lineHeight = 10.sp,
        modifier = Modifier.clickable { open = !open })
    if (open) {
        for (c in credits) Text(c, color = DIM, fontSize = 9.sp, lineHeight = 10.sp)
        Text("ODbL licence: opendatacommons.org/licenses/odbl/1-0/", color = MID, fontSize = 9.sp, lineHeight = 10.sp,
            modifier = Modifier.clickable { openUrl("https://opendatacommons.org/licenses/odbl/1-0/") })
    }
}

private fun openUrl(url: String): Unit = js("window.open(url, '_blank', 'noopener')")

/** Optional Telegram login (only when the server offers it): history then follows the user, not the browser. */
@Composable
private fun LoginRow(store: Store) {
    LaunchedEffect(Unit) { store.loadLogin() }
    val l = store.login ?: return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (l.user == null) SmallButton("LOG IN WITH TELEGRAM", SEL) { store.logIn() }
        else {
            Text(l.user, color = MID, fontSize = 11.sp)
            SmallButton("LOG OUT", DIM) { store.logOut() }
        }
    }
}

/** This browser's recorded sessions; a click opens one in the viewer. */
@Composable
private fun HistoryList(store: Store) {
    LaunchedEffect(Unit) { store.loadHistory() }
    val list = store.history
    when {
        list == null && !store.historyAvailable -> return Text("History unavailable right now.", color = DIM, fontSize = 11.sp)
        list == null -> return Text("Loading…", color = DIM, fontSize = 11.sp)
        list.isEmpty() -> return Text("No recorded games yet. Games you finish, or play for 30 s or more, appear here.", color = DIM, fontSize = 11.sp)
    }
    for (m in list.orEmpty()) Row(Modifier.fillMaxWidth().border(1.dp, DIM).clickable { store.openHistory(m.sessionId) }.padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(dateTime(m.startedAt), color = DIM, fontSize = 11.sp)
        Text("${m.airport}  ${m.scenario}", fontSize = 11.sp, modifier = Modifier.weight(1f))
        Text("%d:%02d".fmt((m.durationS / 60).toInt(), (m.durationS % 60).toInt()), color = DIM, fontSize = 11.sp)
        Text("${m.score}", fontSize = 11.sp)
        Text(if (m.ended) m.grade else "…", color = MID, fontSize = 11.sp)
    }
    if (store.historyMore) SmallButton("OLDER", MID) { store.loadHistory(more = true) }
}

/** Playback of a recorded session: play/pause, speed, scrubber. */
@Composable
private fun ViewerControls(store: Store, v: Viewer) {
    Column(Modifier.fillMaxWidth().border(1.dp, SEL).padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text("REPLAY  ${v.detail.meta.scenario}  ${dateTime(v.detail.meta.startedAt)}", color = SEL, fontWeight = FontWeight.Medium, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            SmallButton("CLOSE", MID) { store.closeViewer() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            SmallButton(if (v.playing) "PAUSE" else "PLAY", if (v.playing) MID else SEL) {
                if (!v.playing && v.t >= v.end) store.seek(0.0)
                v.playing = !v.playing
            }
            for (x in listOf(1, 2, 4, 8, 16)) SmallButton("${x}x", if (v.speed == x) SEL else DIM) { v.speed = x }
            Text("%d:%02d / %d:%02d".fmt((v.t / 60).toInt(), (v.t % 60).toInt(), (v.end / 60).toInt(), (v.end % 60).toInt()), color = MID, fontSize = 11.sp)
        }
        Scrubber(v.t / v.end.coerceAtLeast(1.0)) { f -> store.seek(f * v.end) }
        // a live session from here: only on the sim version that recorded it (it is re-run, not just drawn)
        if (v.detail.meta.simVersion == SIM_VERSION && v.detail.log.isNotEmpty()) SmallButton("CONTINUE FROM HERE", SEL) { store.continueFromViewer() }
        else Text(if (v.detail.meta.simVersion != SIM_VERSION) "Continue from here: recorded on an older sim version" else "Continue from here: this recording has no log",
            color = DIM, fontSize = 11.sp)
        Text("Final score ${v.detail.meta.score} · ${v.detail.meta.landed} landed" + (v.detail.meta.endReason.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""),
            color = DIM, fontSize = 11.sp)
    }
}

/** A playback position bar: click or drag to move; [f] 0..1. */
@Composable
private fun Scrubber(f: Double, onSeek: (Double) -> Unit) {
    var w by remember { mutableStateOf(1) }
    fun at(x: Float) = (x / w).toDouble().coerceIn(0.0, 1.0)
    androidx.compose.foundation.Canvas(
        Modifier.fillMaxWidth().height(18.dp)
            .onSizeChanged { w = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) { detectTapGestures { onSeek(at(it.x)) } }
            .pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> onSeek(at(change.position.x)) } },
    ) {
        val y = size.height / 2
        drawLine(DIM, Offset(0f, y), Offset(size.width, y), 2f)
        drawLine(SEL, Offset(0f, y), Offset((size.width * f).toFloat(), y), 3f)
        drawCircle(SEL, 6f, Offset((size.width * f).toFloat(), y))
    }
}

/** Score changes grouped by reason: count and points, biggest losses first. */
private fun scoreByReason(ev: List<ScoreEventDto>): List<Triple<String, Int, Int>> =
    ev.groupBy { it.reason }.map { (r, l) -> Triple(REASONS[r] ?: r, l.size, l.sumOf { it.delta }) }.sortedBy { it.third }

private val REASONS = mapOf(
    "landed" to "Landed", "handoff" to "Handed to tower", "departed" to "Departed", "go_around" to "Go-arounds",
    "left_sector" to "Left the sector", "left_low" to "Left the sector low", "sep_loss" to "Separation losses",
    "wake" to "Wake spacing", "unanswered" to "Calls not answered", "collision" to "Collisions",
    "efficiency" to "Track miles", "descent" to "Continuous descents", "climb" to "Continuous climbs", "delay" to "Delay",
    "spacing" to "Tight spacing on final", "workload" to "Extra instructions", "gap" to "Gaps for tower",
)

/** For each penalty in the debrief: what would have avoided it. */
private val ADVICE = mapOf(
    "sep_loss" to "keep 3 NM or 1000 ft: give one of them a level or a heading a little earlier",
    "wake" to "behind a heavy keep 5 NM on final (4 if both heavy): slow the follower or vector it wider",
    "go_around" to "establish it stable on the localiser, below the glide path, with the runway clear",
    "left_sector" to "turn it back before the sector edge",
    "left_low" to "climb departures above FL100 before they reach the end of the SID",
    "efficiency" to "fewer extended vectors: turn it in earlier, or give a shortcut when the sequence allows",
    "delay" to "hold or orbit only to make room behind traffic ahead",
    "workload" to "one clear instruction instead of several corrections",
    "unanswered" to "answer every call (roger, or an instruction), and tower's release requests (REL or NREL)",
    "gap" to "slow the arrival behind, or vector it wider, as soon as tower asks for the gap",
    "collision" to "watch the conflict alerts and act early",
)

@Composable
private fun SummaryCard(m: SummaryMsg, previousBest: Int?, modifier: Modifier, onReplay: (Long) -> Unit = {}, onClose: () -> Unit) {
    Column(
        modifier.width(380.dp).background(PANEL).border(1.dp, MID).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row {
            Text(m.scenarioName.uppercase(), fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            Text(m.grade, fontWeight = FontWeight.Medium, fontSize = 28.sp, color = if (m.grade in setOf("S", "A")) GREEN else if (m.grade == "D") ALERT else EMERG)
        }
        Text(m.reason, color = DIM)
        Text("Duration      %d:%02d".fmt((m.durationS / 60).toInt(), (m.durationS % 60).toInt()))
        Text("Landed        ${m.landed}")
        Text("Final spacing " + (m.avgSpacingNm?.let { "%s NM (target %s)".fmt((it * 10).roundToInt() / 10.0, ((m.targetSpacingNm ?: 0.0) * 10).roundToInt() / 10.0) } ?: "-"))
        Text("Sep. losses   ${m.sepLosses}", color = if (m.sepLosses > 0) ALERT else GREEN)
        Text("Go-arounds    ${m.goArounds}", color = if (m.goArounds > 0) EMERG else GREEN)
        Text("No handoff    ${m.missingHandoffs}", color = if (m.missingHandoffs > 0) EMERG else GREEN)
        Text("Score         ${m.score}", fontWeight = FontWeight.Medium)
        for ((name, n, pts) in scoreByReason(m.events))
            Text("  %-20s %3d  %s".fmt(name, n, if (pts > 0) "+$pts" else if (pts < 0) "−${-pts}" else "0"), fontSize = 11.sp, color = if (pts < 0) ALERT else MID)
        if (m.flights.isNotEmpty()) {
            Text("PER AIRCRAFT        pts   NM (pub)  delay  instr", color = MID, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
            Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                for (f in m.flights.sortedBy { it.points }) Text("  %-9s %s %5s  %4d %5s  %4s  %4d".fmt(
                    f.cs, if (f.departure) "D" else "A", if (f.points > 0) "+${f.points}" else f.points.toString(), f.trackNm,
                    f.nominalNm?.let { "($it)" } ?: "", if (f.delayS >= 60) "${f.delayS / 60}m" else "-", f.instructions,
                ), fontSize = 11.sp, color = if (f.points < 0) ALERT else MID)
            }
        }
        val penalties = m.events.filter { it.delta < 0 }
        if (penalties.isNotEmpty()) {
            Text("WHAT COST POINTS", color = MID, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
            Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                for (e in penalties) {
                    Text("  %d:%02d  −%d  %s".fmt((e.t / 60).toInt(), (e.t % 60).toInt(), -e.delta, e.text), fontSize = 11.sp, color = ALERT)
                    ADVICE[e.reason]?.let { Text("        → $it", fontSize = 11.sp, color = MID) }
                }
            }
        }
        m.seed?.let { Text("Traffic seed  " + (if (it == 0L) "exact replay" else it.toString()), color = DIM) }
        Text(when {
            previousBest == null -> "First result for this scenario"
            m.score > previousBest -> "New personal best (was $previousBest)"
            else -> "Personal best $previousBest"
        }, color = if (previousBest == null || m.score > previousBest) GREEN else DIM)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("CLOSE", MID, onClose)
            m.seed?.let { seed -> SmallButton("SAME TRAFFIC AGAIN", MID) { onReplay(seed) } }
        }
    }
}

/** Every command and procedure, from atc.helpSections (checked against the parser by HelpTest), over the scope. */
@Composable
private fun HelpPage(store: Store, modifier: Modifier) {
    val sections = remember { runCatching { atc.helpSections(atc.Airspace.load(store.static?.airport?.ifEmpty { null } ?: atc.DEFAULT_AIRPORT)) }.getOrNull() }
    Column(modifier.background(BG).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("HELP · COMMANDS AND PROCEDURES", fontWeight = FontWeight.Medium, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            SmallButton("CLOSE", MID) { store.showHelp = false }
        }
        if (sections == null) Text("Help is available once the airspace has loaded.", color = DIM)
        for (sec in sections.orEmpty()) {
            Text(sec.title.uppercase(), color = SEL, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            Text(sec.text, color = MID)
            for (e in sec.entries) Column(Modifier.fillMaxWidth().border(1.dp, DIM, MaterialTheme.shapes.small).padding(8.dp)) {
                Text(e.title, fontWeight = FontWeight.Medium)
                Text(e.what, color = MID, fontSize = 12.sp)
                if (e.short.isNotEmpty()) Text("short: " + e.short.joinToString("   "), color = GREEN, fontSize = 12.sp)
                for (p in e.phrases) Text("“$p”", color = MID, fontSize = 12.sp)
            }
        }
    }
}
