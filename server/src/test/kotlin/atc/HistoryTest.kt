package atc

import atc.protocol.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.builtins.ListSerializer
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.*

/** Session history: recording, the upload and its limits, the read side, and the size budget. */
class HistoryTest {
    private val air = Airspace.load()
    private val sid = "browser-aaaa1111"
    private val id = "0f8fad5b-d9cb-469f-a165-70867728950e"

    private fun gzip(s: String) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(s.toByteArray()) } }.toByteArray()

    /** A recorded session: the uploads, and what the scope showed at each sample time. */
    private fun record(scenario: String, seconds: Int, uploadEvery: Int = 60, seed: Int = 3): Pair<List<UploadDto>, Map<Double, List<PlaneDto>>> {
        val g = GameCore(air, out = {}); val log = mutableListOf<LogEntry>()
        g.record = { e -> val last = log.lastOrNull(); if (e is LogEntry.Ticks && last is LogEntry.Ticks && last.dt == e.dt) log[log.lastIndex] = last.copy(n = last.n + e.n) else log += e }
        g.start(g.newSpec(scenario, Position.APPROACH, null, timed = false, Random(seed)))
        val rec = Recorder(g, id, 1_700_000_000_000)
        val shown = mutableMapOf<Double, List<PlaneDto>>()
        val ups = mutableListOf<UploadDto>()
        rec.afterStep(); shown[0.0] = g.planeDtos(g.sim!!)
        for (i in 1..seconds) {
            if (!g.running) break
            g.step(if (i % 200 < 100) 1.0 else 2.0); if (i % 37 == 0) g.command(null, "SAY AGAIN"); rec.afterStep()
            val t = g.sim!!.simTime
            if (t % TRACK_EVERY_S == 0.0) shown[t] = g.planeDtos(g.sim!!)
            if (i % uploadEvery == 0) rec.take(log)?.let { ups += it }
        }
        if (g.running) g.stop()
        rec.afterStep()
        rec.take(log, force = true)?.let { ups += it }
        lastLog = log; lastSpec = g.spec
        return ups to shown
    }

    /** The log of the last [record]ed session. */
    private var lastLog: List<LogEntry> = emptyList()
    private var lastSpec: RunSpec? = null

    /** The recording as the store returns it: the uploads merged. */
    private fun detailOf(ups: List<UploadDto>): SessionDetailDto {
        val st = MemoryHistory(); ups.forEach { st.write(sid, it) }
        return st.detail(id)!!
    }

    @Test fun continuingFromTheMiddleRebuildsTheRecordedState() {
        val (ups, shown) = record("peak", 800, uploadEvery = 100)
        val d = detailOf(ups)
        val mid = d.meta.durationS / 2 + 0.7 // between samples: snaps back to the sample before
        val g = GameCore(air, out = {})
        val r = rebuildTo(g, d, mid)
        assertTrue(r is ForkResult.Rebuilt, r.toString())
        val at = r.t
        assertTrue(at <= mid && at > mid - 2 * TRACK_EVERY_S * 2, "$at")
        // the planes as the original showed them then, and the score as it stood
        val want = shown.getValue(at).associateBy { it.cs }
        val got = g.planeDtos(g.sim!!).associateBy { it.cs }
        assertEquals(want.keys, got.keys)
        for ((cs, p) in want) { val q = got.getValue(cs); assertEquals(p.x, q.x, 1e-9); assertEquals(p.y, q.y, 1e-9); assertEquals(p.alt, q.alt, 1e-9); assertEquals(p.phase, q.phase) }
        assertEquals(d.events.filter { it.kind == "score" && it.t <= at }.sumOf { it.delta }, g.sim!!.score)
        // and it goes on live
        assertTrue(g.running); g.step(1.0); assertTrue(g.sim!!.simTime > at)
    }

    @Test fun aRecordingThatDoesNotReplayIsRefused() {
        val (ups, _) = record("peak", 400, uploadEvery = 100)
        val d = detailOf(ups)
        val t = d.track.last { it.t < 300 }.t
        val bent = d.copy(track = d.track.map { if (it.t == t) it.copy(x = it.x + 0.5) else it })
        assertEquals(ForkResult.Refused("can't reproduce this session exactly"), rebuildTo(GameCore(air, out = {}), bent, t))
        assertEquals(ForkResult.Refused("recorded on an older sim version"),
            rebuildTo(GameCore(air, out = {}), d.copy(meta = d.meta.copy(simVersion = SIM_VERSION - 1)), t))
    }

    @Test fun theUploadedLogRebuildsTheRun() {
        val (ups, _) = record("peak", 700, uploadEvery = 90)
        // rows by seq, a later upload replacing an earlier one (the growing tick run), as the store keeps them
        val rows = ups.flatMap { it.log }.associateBy { it.seq }.toSortedMap().values.toList()
        assertEquals(rows.indices.toList(), rows.map { it.seq })
        assertEquals(lastLog, rows.map { it.toEntry()!! })
        assertTrue(rows.any { it.kind == "c" } && rows.any { it.kind == "t" && it.dtMs == 2000 })
        // the session columns are the whole RunSpec
        assertEquals(lastSpec, ups.last().meta.runSpec())
        assertEquals(SIM_VERSION, ups.last().meta.simVersion)
    }

    private fun ApplicationTestBuilder.app(store: HistoryStore) = application {
        module(air, speech = { null }, history = { store }, build = BUILD_ID)
    }

    @Test fun uploadListAndViewBack() = testApplication {
        val store = MemoryHistory(); app(store)
        val (ups, shown) = record("peak", 900, uploadEvery = 150)
        for ((i, u) in ups.withIndex()) {
            val body = HistoryJson.encodeToString(UploadDto.serializer(), u)
            val r = if (i % 2 == 0) client.post("/sessions/$id?sid=$sid") { setBody(gzip(body)); header("X-Body-Encoding", "gzip") }
                else client.post("/sessions/$id?sid=$sid") { setBody(body) }
            assertEquals(HttpStatusCode.NoContent, r.status, r.bodyAsText())
        }
        val list = HistoryJson.decodeFromString(ListSerializer(SessionMetaDto.serializer()), client.get("/sessions?sid=$sid").bodyAsText())
        assertEquals(id, list.single().sessionId)
        assertTrue(list.single().ended)
        val d = HistoryJson.decodeFromString(SessionDetailDto.serializer(), client.get("/sessions/$id?sid=$sid").bodyAsText())
        // the viewer's frames are what the scope showed then (aircraft on the airport are the ground view's)
        assertTrue(d.track.any { it.phase.startsWith(GROUND_PREFIX) }, "the departures at their stands are recorded")
        val frames = d.track.filter { !it.phase.startsWith(GROUND_PREFIX) }.groupBy { it.t }
        for ((t, planes) in shown) {
            val rows = frames[t].orEmpty().associateBy { it.cs }
            assertEquals(planes.map { it.cs }.toSet(), rows.keys, "t=$t")
            for (p in planes) { val r = rows.getValue(p.cs); assertEquals(p.x, r.x, 0.001); assertEquals(p.y, r.y, 0.001); assertTrue(kotlin.math.abs(p.alt - r.alt) <= 1.0, "alt"); assertEquals(p.phase, r.phase) }
        }
        assertTrue(d.events.any { it.kind == "radio" && it.source == "pilot" })
        assertTrue(d.events.any { it.kind == "weather" })
        // no row twice
        assertEquals(d.track.size, d.track.map { it.t to it.cs }.toSet().size)
        assertEquals(d.meta.score, d.events.filter { it.kind == "score" }.sumOf { it.delta })
    }

    @Test fun anotherBrowserSeesNothing() = testApplication {
        val store = MemoryHistory(); app(store)
        val up = record("quiet", 120, uploadEvery = 1000).first.last()
        assertEquals(HttpStatusCode.NoContent, client.post("/sessions/$id?sid=$sid") { setBody(HistoryJson.encodeToString(UploadDto.serializer(), up)) }.status)
        val other = "browser-bbbb2222"
        assertEquals("[]", client.get("/sessions?sid=$other").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.get("/sessions/$id?sid=$other").status)
        // nor write into it
        assertEquals(HttpStatusCode.Forbidden, client.post("/sessions/$id?sid=$other") { setBody(HistoryJson.encodeToString(UploadDto.serializer(), up)) }.status)
    }

    @Test fun aTabFromBeforeADeployKeepsSaving() = testApplication {
        val store = MemoryHistory(); app(store)
        val up = record("quiet", 120, uploadEvery = 1000).first.last()
        val old = up.copy(meta = up.meta.copy(build = "6895a81"))
        assertEquals(HttpStatusCode.NoContent, client.post("/sessions/$id?sid=$sid") { setBody(HistoryJson.encodeToString(UploadDto.serializer(), old)) }.status)
        assertEquals("6895a81", store.detail(id)!!.meta.build)
    }

    @Test fun badUploadsAreRefused() = testApplication {
        val store = MemoryHistory(); app(store)
        val up = record("quiet", 120, uploadEvery = 1000).first.last()
        fun body(u: UploadDto) = HistoryJson.encodeToString(UploadDto.serializer(), u)
        assertEquals(HttpStatusCode.BadRequest, client.post("/sessions/$id?sid=$sid") { setBody(body(up.copy(meta = up.meta.copy(build = "not a build id!")))) }.status, "junk build")
        assertEquals(HttpStatusCode.BadRequest, client.post("/sessions/$id?sid=$sid") { setBody("{not json") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/sessions/$id?sid=x") { setBody(body(up)) }.status, "bad sid")
        assertEquals(HttpStatusCode.BadRequest, client.post("/sessions/0f8fad5b-d9cb-469f-a165-000000000000?sid=$sid") { setBody(body(up)) }.status, "id mismatch")
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/sessions/$id?sid=$sid") { setBody(ByteArray(HistoryLimits.MAX_BODY + 10)) }.status)
        // a gzip bomb: small packed, too big unpacked
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/sessions/$id?sid=$sid") { setBody(gzip(" ".repeat(HistoryLimits.MAX_JSON + 10))); header("X-Body-Encoding", "gzip") }.status)
        assertTrue(store.list(sid).isEmpty())
    }

    @Test fun theListPagesThroughEverySession() {
        val st = MemoryHistory()
        val n = HISTORY_PAGE * 2 + 7
        repeat(n) { st.write(sid, UploadDto(SessionMetaDto("00000000-0000-4000-8000-%012d".format(it), BUILD_ID, "s", "approach", true, startedAt = 1000L + it))) }
        val seen = mutableListOf<SessionMetaDto>()
        var before: Long? = null
        while (true) {
            val page = st.list(sid, HISTORY_PAGE, before)
            seen += page
            if (page.size < HISTORY_PAGE) break
            before = page.last().startedAt
        }
        assertEquals(n, seen.size); assertEquals(n, seen.map { it.sessionId }.toSet().size)
        assertEquals(seen.sortedByDescending { it.startedAt }, seen)
    }

    @Test fun valuesAreClampedAndJunkDropped() {
        val up = UploadDto(SessionMetaDto(id, BUILD_ID, "x".repeat(500), "weird", true, startedAt = 1, score = Int.MAX_VALUE),
            track = listOf(
                TrackRowDto(10.0, "MAS1", "A320", 9e9, -9e9, 999_999, 9999, 99999, 0, 0, 0, 0, "VECTORED", "H270"),
                TrackRowDto(10.0, "<script>", "A320", 0.0, 0.0, 0, 0, 0, 0, 0, 0, 0, "VECTORED", ""),
            ),
            events = listOf(EventRowDto(1.0, "radio", "pilot", text = "y".repeat(5000)), EventRowDto(1.0, "evil", text = "z")))
        val s = sanitize(up)!!
        assertEquals(32, s.meta.scenario.length); assertEquals("approach", s.meta.position); assertEquals(1_000_000, s.meta.score)
        assertEquals(listOf("MAS1"), s.track.map { it.cs })
        with(s.track.single()) { assertEquals(500.0, x); assertEquals(-500.0, y); assertEquals(70_000, alt); assertEquals(360, hdg); assertEquals(1500, gs) }
        assertEquals(listOf("radio"), s.events.map { it.kind }); assertEquals(500, s.events.single().text.length)
        assertNull(sanitize(up.copy(meta = up.meta.copy(sessionId = "../../x"))))
    }

    @Test fun rateLimitAndRowCap() = testApplication {
        val store = object : HistoryStore by MemoryHistory() {
            override fun trackRows(id: String) = HistoryLimits.MAX_TRACK_ROWS - 5L
        }
        app(store)
        val up = record("quiet", 120, uploadEvery = 1000).first.last()
        val body = HistoryJson.encodeToString(UploadDto.serializer(), up)
        assertTrue(up.track.size > 5)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.post("/sessions/$id?sid=$sid") { setBody(body) }.status, "row cap")
        // 12 a minute per browser
        var last = HttpStatusCode.OK
        repeat(HistoryLimits.UPLOADS_PER_MIN_SID + 2) { last = client.post("/sessions/$id?sid=$sid") { setBody(body) }.status }
        assertEquals(HttpStatusCode.TooManyRequests, last)
    }

    @Test fun aRebuiltSessionRecordsOnlyWhatCameAfterTheUpload() {
        val g = GameCore(air, out = {}); val log = mutableListOf<LogEntry>(); g.record = { log += it }
        val spec = g.newSpec("peak", Position.APPROACH, null, timed = false, Random(2))
        g.start(spec)
        val rec = Recorder(g, id, 1)
        repeat(300) { g.step(1.0); rec.afterStep() }
        val first = rec.take(log)!!
        repeat(100) { g.step(1.0); rec.afterStep() }
        val second = rec.take(log)!!
        // a reload after the first upload: rebuilt from the log, recording from where the upload stopped
        val b = GameCore(air, out = {}); b.replaying = true; b.start(spec)
        val rec2 = Recorder(b, id, 1, uploadedUntil = first.meta.durationS)
        for (e in log) if (e is LogEntry.Ticks) repeat(e.n) { b.step(e.dt); rec2.afterStep() } else if (e is LogEntry.Command) b.command(e.callsign, e.text, e.nlu)
        b.replaying = false
        val again = rec2.take(log)!!
        assertEquals(second.track, again.track)
        assertEquals(second.events.filter { it.kind != "atis" }.map { it.t to it.text }, again.events.filter { it.kind != "atis" }.map { it.t to it.text })
    }

    /** Busy traffic for an hour, as uploaded (gzip JSON): within the 1–2 MB/hour budget. */
    @Test fun anHourFitsTheSizeBudget() {
        val (ups, _) = record("endless", 3600, seed = 6)
        val bytes = ups.sumOf { gzip(HistoryJson.encodeToString(UploadDto.serializer(), it)).size }
        val rows = ups.sumOf { it.track.size }
        println("HISTORY 1h endless: $rows track rows, ${ups.sumOf { it.events.size }} events, ${bytes / 1024} KB gzip in ${ups.size} uploads")
        assertTrue(bytes < 2 * 1024 * 1024, "$bytes bytes")
        assertTrue(ups.all { gzip(HistoryJson.encodeToString(UploadDto.serializer(), it)).size < HistoryLimits.MAX_BODY })
    }
}
