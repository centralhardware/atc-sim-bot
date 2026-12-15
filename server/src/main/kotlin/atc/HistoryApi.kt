package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.jvm.javaio.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/** Limits on the anonymous, public history upload. */
object HistoryLimits {
    const val MAX_BODY = 2 * 1024 * 1024          // as sent (gzip)
    const val MAX_JSON = 24 * 1024 * 1024         // unpacked
    const val MAX_TRACK_ROWS = 300_000            // per session
    const val MAX_ROWS_PER_UPLOAD = 20_000
    const val MAX_LOG_ROWS = 20_000              // per upload
    const val UPLOADS_PER_MIN_SID = 12
    const val UPLOADS_PER_MIN_IP = 40
    const val READS_PER_MIN_IP = 60
}

private val UUID_RE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
val SID_RE = Regex("[A-Za-z0-9_-]{8,64}")
private val BUILD_RE = Regex("[A-Za-z0-9._-]{1,40}")
private val CS_RE = Regex("[A-Z0-9]{2,8}")
private val KINDS = setOf("radio", "score", "weather", "atis")

/** Sliding one-minute windows per key. */
class RateLimiter(private val perMinute: Int, private val clock: () -> Long = System::currentTimeMillis) {
    private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()
    fun allow(key: String): Boolean {
        val now = clock()
        val q = hits.getOrPut(key) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && now - q.first() > 60_000) q.removeFirst()
            if (q.size >= perMinute) return false
            q.addLast(now); return true
        }
    }
}

private fun String.cap(n: Int) = take(n)
private fun Double.clampTo(lo: Double, hi: Double) = if (isNaN()) lo else coerceIn(lo, hi)

/** Drops what can't be right and clamps the rest; null = reject the whole upload. */
fun sanitize(up: UploadDto): UploadDto? {
    val m = up.meta
    if (!UUID_RE.matches(m.sessionId) || !BUILD_RE.matches(m.build)) return null
    if (up.log.size > HistoryLimits.MAX_LOG_ROWS) return null
    if (up.track.size + up.events.size > HistoryLimits.MAX_ROWS_PER_UPLOAD) return null
    val meta = m.copy(
        scenario = m.scenario.cap(32), position = if (m.position == "departure") "departure" else "approach",
        startedAt = m.startedAt.coerceIn(0, System.currentTimeMillis() + 3_600_000), endReason = m.endReason.cap(200),
        durationS = m.durationS.clampTo(0.0, 7 * 86400.0), score = m.score.coerceIn(-1_000_000, 1_000_000),
        landed = m.landed.coerceIn(0, 60_000), sepLosses = m.sepLosses.coerceIn(0, 60_000), goArounds = m.goArounds.coerceIn(0, 60_000),
        missingHandoffs = m.missingHandoffs.coerceIn(0, 60_000), grade = m.grade.cap(2), simVersion = m.simVersion.coerceIn(0, 65_535),
        parentSessionId = m.parentSessionId.lowercase().takeIf { UUID_RE.matches(it) }.orEmpty(),
        forkTMs = m.forkTMs.coerceIn(0, 7 * 86_400_000L),
    )
    val track = up.track.filter { CS_RE.matches(it.cs) }.map { r ->
        r.copy(t = r.t.clampTo(0.0, 7 * 86400.0), type = r.type.cap(8), x = r.x.clampTo(-500.0, 500.0), y = r.y.clampTo(-500.0, 500.0),
            alt = r.alt.coerceIn(-2000, 70_000), hdg = r.hdg.coerceIn(0, 360), gs = r.gs.coerceIn(0, 1500), vs = r.vs.coerceIn(-20_000, 20_000),
            cmdAlt = r.cmdAlt.coerceIn(-2000, 70_000), cmdHdg = r.cmdHdg.coerceIn(0, 360), cmdIas = r.cmdIas.coerceIn(0, 1000),
            phase = r.phase.cap(24), label = r.label.cap(24), rwy = r.rwy.cap(4), route = r.route.cap(16), emergency = r.emergency.cap(16))
    }
    val events = up.events.filter { it.kind in KINDS }.map { e ->
        e.copy(t = e.t.clampTo(0.0, 7 * 86400.0), source = e.source.cap(16), cs = e.cs.filter { CS_RE.matches(it) }.take(4),
            delta = e.delta.coerceIn(-10_000, 10_000), reason = e.reason.cap(24), text = e.text.cap(if (e.kind == "weather") 64_000 else 500))
    }
    val log = up.log.filter { it.kind == "t" || it.kind == "c" }.map { r ->
        r.copy(seq = r.seq.coerceIn(0, 10_000_000), dtMs = r.dtMs.coerceIn(0, 60_000), n = r.n.coerceIn(0, 10_000_000),
            callsign = r.callsign.filter { it.isLetterOrDigit() }.cap(8), text = r.text.cap(500), nlu = r.nlu.cap(4000))
    }
    return UploadDto(meta, track, events, log)
}

private fun InputStream.readCapped(max: Int): ByteArray? {
    val out = ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
    while (true) {
        val n = read(buf); if (n < 0) break
        out.write(buf, 0, n); if (out.size() > max) return null
    }
    return out.toByteArray()
}

/** Refuses an upload and logs why: a silent refusal once cost a player the rest of a session. */
private suspend fun ApplicationCall.refuse(status: HttpStatusCode, why: String, id: String) {
    System.err.println("history upload refused: ${status.value} $why session=$id")
    respond(status, why)
}

/** The client's address behind Traefik (it sets X-Real-Ip), else the socket's. */
private fun ApplicationCall.clientIp() = request.headers["X-Real-Ip"]?.takeIf { it.isNotBlank() } ?: request.local.remoteAddress

/**
 * Session history: POST /sessions/{id}?sid= (UploadDto as JSON; X-Body-Encoding: gzip when packed), GET /sessions?sid=
 * (this browser's sessions, newest first, a page at a time: &before=<started ms>), GET /sessions/{id}?sid= (everything, only for the sid that recorded it).
 * With a Telegram login ([userId] not 0) sessions belong to the user: the list is the user's, and a session claimed by a
 * user is open to that user only, whichever browser asks.
 */
fun Route.historyRoutes(store: () -> HistoryStore?, build: String, clock: () -> Long = System::currentTimeMillis, userId: (ApplicationCall) -> Long = { 0 }) {
    val bySid = RateLimiter(HistoryLimits.UPLOADS_PER_MIN_SID, clock)
    val byIp = RateLimiter(HistoryLimits.UPLOADS_PER_MIN_IP, clock)
    val reads = RateLimiter(HistoryLimits.READS_PER_MIN_IP, clock)
    val rowCounts = ConcurrentHashMap<String, Long>()

    post("/sessions/{id}") {
        val st = store() ?: return@post call.respond(HttpStatusCode.ServiceUnavailable, "history off")
        val sid = call.request.queryParameters["sid"]?.takeIf { SID_RE.matches(it) } ?: return@post call.respond(HttpStatusCode.BadRequest, "sid")
        val id = call.parameters["id"]!!.lowercase().takeIf { UUID_RE.matches(it) } ?: return@post call.respond(HttpStatusCode.BadRequest, "id")
        if (!byIp.allow(call.clientIp()) || !bySid.allow(sid)) return@post call.respond(HttpStatusCode.TooManyRequests, "slow down")
        call.request.contentLength()?.let { if (it > HistoryLimits.MAX_BODY) return@post call.respond(HttpStatusCode.PayloadTooLarge, "too large") }
        val text = withContext(Dispatchers.IO) {
            val raw = call.receiveChannel().toInputStream().readCapped(HistoryLimits.MAX_BODY) ?: return@withContext null
            if (call.request.headers["X-Body-Encoding"] == "gzip") runCatching { GZIPInputStream(raw.inputStream()).readCapped(HistoryLimits.MAX_JSON) }.getOrNull()
            else raw
        }?.decodeToString() ?: return@post call.respond(HttpStatusCode.PayloadTooLarge, "too large")
        val parsed = runCatching { HistoryJson.decodeFromString(UploadDto.serializer(), text) }.getOrNull()
            ?: return@post call.respond(HttpStatusCode.BadRequest, "bad upload")
        if (parsed.meta.sessionId != id) return@post call.respond(HttpStatusCode.BadRequest, "id mismatch")
        // any build: a tab opened before a deploy keeps saving its session (the build is only recorded)
        val up = sanitize(parsed) ?: return@post call.refuse(HttpStatusCode.BadRequest, "bad upload", id)
        withContext(Dispatchers.IO) {
            // a session belongs to the user that claimed it, else to the sid that first sent it
            val user = userId(call)
            st.owner(id)?.let { if (!mayAccess(st, id, it, sid, user)) { System.err.println("history upload refused: 403 not the owner session=$id"); return@withContext HttpStatusCode.Forbidden } }
            val have = rowCounts[id] ?: st.trackRows(id)
            if (have + up.track.size > HistoryLimits.MAX_TRACK_ROWS) return@withContext HttpStatusCode.PayloadTooLarge
            // the first claim wins: a claimed session keeps its user (only that user gets this far)
            st.write(sid, up, st.userOf(id).takeIf { it != 0L } ?: user)
            rowCounts[id] = have + up.track.size
            HttpStatusCode.NoContent
        }.let { call.respond(it) }
    }

    get("/sessions") {
        val st = store() ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, "history off")
        val user = userId(call)
        val sid = call.request.queryParameters["sid"]?.takeIf { SID_RE.matches(it) }
        if (sid == null && user == 0L) return@get call.respond(HttpStatusCode.BadRequest, "sid")
        if (!reads.allow(call.clientIp())) return@get call.respond(HttpStatusCode.TooManyRequests, "slow down")
        val before = call.request.queryParameters["before"]?.toLongOrNull()
        val list = withContext(Dispatchers.IO) { if (user != 0L) st.listUser(user, HISTORY_PAGE, before) else st.list(sid!!, HISTORY_PAGE, before) }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(HistoryJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(SessionMetaDto.serializer()), list), ContentType.Application.Json)
    }

    get("/sessions/{id}") {
        val st = store() ?: return@get call.respond(HttpStatusCode.ServiceUnavailable, "history off")
        val user = userId(call)
        val sid = call.request.queryParameters["sid"]?.takeIf { SID_RE.matches(it) }
        if (sid == null && user == 0L) return@get call.respond(HttpStatusCode.BadRequest, "sid")
        val id = call.parameters["id"]!!.lowercase().takeIf { UUID_RE.matches(it) } ?: return@get call.respond(HttpStatusCode.NotFound)
        if (!reads.allow(call.clientIp())) return@get call.respond(HttpStatusCode.TooManyRequests, "slow down")
        val d = withContext(Dispatchers.IO) { st.owner(id)?.takeIf { mayAccess(st, id, it, sid, user) }?.let { st.detail(id) } } ?: return@get call.respond(HttpStatusCode.NotFound)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(HistoryJson.encodeToString(SessionDetailDto.serializer(), d), ContentType.Application.Json)
    }
}

/** A claimed session is its user's only; an unclaimed one belongs to the browser (sid) that recorded it. */
private fun mayAccess(st: HistoryStore, id: String, ownerSid: String, sid: String?, user: Long): Boolean {
    val claimedBy = st.userOf(id)
    return if (claimedBy != 0L) claimedBy == user else ownerSid == sid
}
