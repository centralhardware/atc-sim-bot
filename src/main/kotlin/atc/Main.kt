package atc

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.math.roundToInt

private val log = LoggerFactory.getLogger("atc")
const val TICK_MS = 3000L
val INFO = listOf("Alpha", "Bravo", "Charlie", "Delta")

class Session(val sim: Sim, val scopeTopic: Long, val scopeMsg: Long) {
    var speed = 1
    var lastScope = ""
    var job: Job? = null
    val info = INFO.random()
}

class Bot(private val tg: Telegram, private val chat: Long, private val air: Airspace) {
    private val lock = Mutex()
    private var session: Session? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    suspend fun run() {
        var offset = 0L
        while (true) {
            val ups = runCatching { tg.updates(offset) }.getOrElse { log.warn("poll: ${it.message}"); delay(5000); continue }
            for (u in ups) {
                val o = u.jsonObject
                offset = o["update_id"]!!.jsonPrimitive.long + 1
                runCatching { handle(o) }.onFailure { log.error("update failed", it) }
            }
        }
    }

    private suspend fun handle(u: JsonObject) {
        u["callback_query"]?.jsonObject?.let { cq ->
            val from = cq["from"]!!.jsonObject["id"]!!.jsonPrimitive.long
            val id = cq["id"]!!.jsonPrimitive.content
            if (from != chat) { tg.answerCallback(id, "Not authorised"); return }
            val data = cq["data"]?.jsonPrimitive?.content ?: return
            val (cs, cmd) = data.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val text = lock.withLock { command(cs, resolveButton(cs, cmd)) }
            tg.answerCallback(id, text?.take(190))
            return
        }
        val m = u["message"]?.jsonObject ?: return
        val from = m["from"]?.jsonObject?.get("id")?.jsonPrimitive?.long
        if (from != chat || m["chat"]!!.jsonObject["id"]!!.jsonPrimitive.long != chat) return
        val text = m["text"]?.jsonPrimitive?.content?.trim() ?: return
        val thread = m["message_thread_id"]?.jsonPrimitive?.long
        when (text.substringBefore(' ').substringBefore('@').lowercase()) {
            "/start" -> start()
            "/stop" -> stop()
            "/speed" -> setSpeed(text.substringAfter(' ', "").trim(), thread)
            "/help" -> tg.send(chat, thread, HELP, html = true)
            else -> lock.withLock { planeMessage(text, thread) }
        }
    }

    private fun resolveButton(cs: String, cmd: String): String {
        val p = session?.sim?.find(cs) ?: return cmd
        fun h(d: Int) = norm360(p.tgtHdg + d).roundToInt().let { if (it == 0) 360 else it }
        fun a(d: Int) = ((p.tgtAlt + d) / 100).roundToInt()
        return when (cmd) {
            "L10" -> "L%03d".format(h(-10))
            "R10" -> "R%03d".format(h(10))
            "D1000" -> if (p.tgtAlt - 1000 >= TRANSITION_ALT) "FL${a(-1000)}" else "A${a(-1000)}"
            "C1000" -> if (p.tgtAlt + 1000 >= TRANSITION_ALT) "FL${a(1000)}" else "A${a(1000)}"
            else -> cmd
        }
    }

    /** Text typed inside a plane topic, or "CS cmds" anywhere during a session. */
    private suspend fun planeMessage(text: String, thread: Long?) {
        val s = session ?: return
        val p = s.sim.active().firstOrNull { it.topicId == thread && thread != null }
        if (p != null) { command(p.callsign, text); return }
        val cs = text.substringBefore(' ')
        if (s.sim.find(cs) != null) command(cs, text.substringAfter(' ', ""))
        else if (thread == s.scopeTopic) tg.send(chat, thread, "Unknown callsign. Type commands in a plane topic, or \"MAS123 H270\" here.")
    }

    /** Must be called under lock. Returns the readback text. */
    private suspend fun command(cs: String, line: String): String? {
        val s = session ?: return "No session — /start"
        val p = s.sim.find(cs) ?: return "$cs is no longer on frequency"
        val cmds = parseCommands(line)
        val reply = if (cmds == null) "Say again, ${p.callsign}" else s.sim.apply(p, cmds)
        p.topicId?.let { tg.send(chat, it, "🧑‍✈️ $reply", buttons = if (p.handedOff) null else planeButtons(p)) }
        if (p.handedOff) p.topicId?.let { tg.editTopic(chat, it, "🛬 ${p.callsign} · ${p.type.code} (tower)") }
        renderScope(s)
        return reply
    }

    private fun planeButtons(p: Plane) = buildJsonArray {
        val cs = p.callsign
        add(buildJsonArray { add(button("◀ 10°", "$cs:L10")); add(button("10° ▶", "$cs:R10")); add(button("▼ 1000", "$cs:D1000")); add(button("▲ 1000", "$cs:C1000")) })
        add(buildJsonArray { add(button("S180", "$cs:S180")); add(button("S160", "$cs:S160")); add(button("DCT VKL", "$cs:DCT VKL")) })
        add(buildJsonArray {
            if (p.locEst) add(button("📻 HO tower", "$cs:HO"))
            else air.runways.filter { it.active }.forEach { add(button("ILS ${it.id}", "$cs:ILS ${it.id}")) }
            add(button("GA", "$cs:GA"))
        })
    }

    private suspend fun start() = lock.withLock {
        if (session != null) { tg.send(chat, null, "Session already running. /stop first."); return }
        val topic = tg.createTopic(chat, "📡 Scope") ?: run { tg.send(chat, null, "Could not create a topic — is threaded mode on?"); return }
        val msg = tg.send(chat, topic, "Starting…") ?: return
        val s = Session(Sim(air), topic, msg)
        session = s
        tg.send(chat, null, "Kuala Lumpur Approach open. Runways 32L/32R, information ${s.info}. Scope is in 📡 Scope; each arrival gets its own topic. /help for the command grammar.")
        s.job = scope.launch { loop(s) }
    }

    private suspend fun loop(s: Session) {
        while (currentCoroutineContext().isActive) {
            lock.withLock {
                if (session !== s) return
                val events = s.sim.tick(TICK_MS / 1000.0 * s.speed)
                for (e in events) onEvent(s, e)
                renderScope(s)
            }
            delay(TICK_MS)
        }
    }

    private suspend fun onEvent(s: Session, e: Event) {
        val p = e.plane
        when (e) {
            is Event.Spawned -> {
                p.topicId = tg.createTopic(chat, "✈️ ${p.callsign} · ${p.type.code}")
                p.topicId?.let {
                    tg.send(chat, it, "🧑‍✈️ Kuala Lumpur Approach, ${p.telephony} ${p.callsign.drop(3)} (${p.callsign}), " +
                        "${altLabel(p.alt)}, inbound ${e.fix}, information ${s.info}", buttons = planeButtons(p))
                }
            }
            is Event.Established -> p.topicId?.let {
                tg.send(chat, it, "🧑‍✈️ Established localiser ${e.runway}, ${p.callsign}", buttons = planeButtons(p))
            }
            is Event.WentAround -> p.topicId?.let {
                tg.send(chat, it, "🧑‍✈️ Going around, ${e.reason}, ${p.callsign} (−5)", buttons = planeButtons(p))
            }
            is Event.SepLoss -> { for (q in listOf(p, e.other)) q.topicId?.let { tg.send(chat, it, "⚠️ Separation lost with ${if (q === p) e.other.callsign else p.callsign} (−5)") } }
            is Event.Landed -> retire(p, "🛬 Landed ${e.runway} (+${e.points})")
            is Event.LeftSector -> retire(p, "↗️ Left the sector (−10)")
        }
    }

    private fun retire(p: Plane, why: String) {
        val t = p.topicId ?: return
        scope.launch {
            tg.send(chat, t, why)
            tg.closeTopic(chat, t)
            delay(15_000)
            tg.deleteTopic(chat, t)
        }
    }

    private suspend fun renderScope(s: Session) {
        val text = s.sim.renderScope(s.speed)
        if (text == s.lastScope) return
        s.lastScope = text
        tg.edit(chat, s.scopeMsg, "<pre>" + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</pre>", html = true)
    }

    private suspend fun setSpeed(arg: String, thread: Long?) = lock.withLock {
        val s = session ?: run { tg.send(chat, thread, "No session — /start"); return }
        val v = arg.toIntOrNull()
        if (v !in setOf(1, 2, 4)) { tg.send(chat, thread, "Usage: /speed 1|2|4"); return }
        s.speed = v!!
        tg.send(chat, thread, "Sim speed x$v")
    }

    private suspend fun stop() = lock.withLock {
        val s = session ?: run { tg.send(chat, null, "No session running."); return }
        session = null
        s.job?.cancel()
        for (p in s.sim.active()) p.topicId?.let { tg.closeTopic(chat, it); tg.deleteTopic(chat, it) }
        renderScope(s)
        tg.closeTopic(chat, s.scopeTopic)
        tg.send(chat, null, "Approach closed. Final score ${s.sim.score}, ${s.sim.landed} landed.")
    }
}

val HELP = """
<b>KUL Approach — commands</b> (type in a plane's topic, or "MAS123 …" in Scope)
<code>H270</code> heading · <code>L270</code>/<code>R270</code> turn left/right
<code>A50</code> 5000 ft · <code>FL120</code> flight level · <code>S210</code> speed
<code>DCT VKL</code> direct to a fix · <code>ILS 32L</code>/<code>ILS 32R</code> cleared approach
<code>GA</code> go around · <code>HO</code> hand off to tower (once established)
Several per line: <code>H300 A40 S200</code>
/start · /stop · /speed 1|2|4
Score: landing +10 (+5 without handoff), handoff +2, separation loss −5, go-around −5, leaving the sector −10. Separation 3 NM / 1000 ft.
""".trimIndent()

fun main() {
    val token = System.getenv("TELEGRAM_BOT_TOKEN") ?: error("TELEGRAM_BOT_TOKEN not set")
    val chat = System.getenv("ALLOWED_CHAT_ID")?.toLong() ?: 428985392L
    runBlocking { Bot(Telegram(token), chat, Airspace.load()).run() }
}
