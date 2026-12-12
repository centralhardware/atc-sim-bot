package atc

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.inmo.tgbotapi.abstracts.FromUser
import dev.inmo.tgbotapi.types.message.abstracts.ContentMessage
import dev.inmo.tgbotapi.types.message.content.TextContent
import dev.inmo.tgbotapi.types.queries.callback.DataCallbackQuery
import dev.inmo.tgbotapi.types.update.CallbackQueryUpdate
import dev.inmo.tgbotapi.types.update.MessageUpdate
import dev.inmo.tgbotapi.types.update.abstracts.Update
import dev.inmo.tgbotapi.utils.extensions.threadIdOrNull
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
        tg.updates().collect { u -> runCatching { handle(u) }.onFailure { log.error("update failed", it) } }
    }

    private suspend fun handle(u: Update) {
        if (u is CallbackQueryUpdate) {
            val cq = u.data
            if (cq.user.id.chatId.long != chat) { tg.answerCallback(cq, "Not authorised"); return }
            val data = (cq as? DataCallbackQuery)?.data ?: return
            val (cs, cmd) = data.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val text = lock.withLock { command(cs, resolveButton(cs, cmd)) }
            tg.answerCallback(cq, text?.take(190))
            return
        }
        val m = (u as? MessageUpdate)?.data as? ContentMessage<*> ?: return
        val from = (m as? FromUser)?.from?.id?.chatId?.long
        if (from != chat || m.chat.id.chatId.long != chat) return
        val text = (m.content as? TextContent)?.text?.trim() ?: return
        val thread = m.threadIdOrNull?.long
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
        fun h(d: Int) = norm360(p.cmdHdg + d).roundToInt().let { if (it == 0) 360 else it }
        fun a(d: Int) = ((p.cmdAlt + d) / 100).roundToInt()
        return when (cmd) {
            "L10" -> "L%03d".format(h(-10))
            "R10" -> "R%03d".format(h(10))
            "D1000" -> if (p.cmdAlt - 1000 >= TRANSITION_ALT) "FL${a(-1000)}" else "A${a(-1000)}"
            "C1000" -> if (p.cmdAlt + 1000 >= TRANSITION_ALT) "FL${a(1000)}" else "A${a(1000)}"
            else -> cmd
        }
    }

    /** Text typed inside a plane topic, or "CS cmds" anywhere during a session. */
    private suspend fun planeMessage(text: String, thread: Long?) {
        val s = session ?: return
        val p = s.sim.active().firstOrNull { it.topicId == thread && thread != null }
        if (p != null) { command(p.callsign, text); return }
        val (cs, rest) = splitCallsign(text, air) ?: (text.substringBefore(' ') to text.substringAfter(' ', ""))
        if (s.sim.find(cs) != null) command(cs, rest)
        else if (thread == s.scopeTopic) tg.send(chat, thread, "Unknown callsign. Type commands in a plane topic, or \"MAS123 H270\" here.")
    }

    /** Must be called under lock. Returns the readback text. */
    private suspend fun command(cs: String, line: String): String? {
        val s = session ?: return "No session — /start"
        val p = s.sim.find(cs) ?: return "$cs is no longer on frequency"
        val cmds = parseLine(splitCallsign(line, air)?.takeIf { it.first.equals(p.callsign, true) }?.second ?: line, air)
        val (reply, event) = if (cmds == null) "Say again, ${Phrase.callsign(p)}" to null else s.sim.apply(p, cmds)
        val withTower = p.phase == Phase.HANDED_OFF
        p.topicId?.let { tg.send(chat, it, "🧑‍✈️ $reply", buttons = if (withTower) null else planeButtons(p)) }
        if (withTower && event != null) p.topicId?.let { tg.editTopic(chat, it, "🛬 ${p.callsign} · ${p.type.code} (tower)") }
        renderScope(s)
        return reply
    }

    private fun planeButtons(p: Plane): List<List<Btn>> {
        val cs = p.callsign
        return listOf(
            listOf(Btn("◀ 10°", "$cs:L10"), Btn("10° ▶", "$cs:R10"), Btn("▼ 1000", "$cs:D1000"), Btn("▲ 1000", "$cs:C1000")),
            listOf(Btn("S180", "$cs:S180"), Btn("S160", "$cs:S160"), Btn("DCT VKL", "$cs:DCT VKL"), Btn("Resume STAR", "$cs:RS")),
            (if (p.phase == Phase.ESTABLISHED || p.phase == Phase.ON_GLIDESLOPE) listOf(Btn("📻 HO tower", "$cs:HO"))
             else air.runways.filter { it.active }.map { Btn("ILS ${it.id}", "$cs:ILS ${it.id}") }) + Btn("GA", "$cs:GA"),
        )
    }

    private suspend fun start(): Unit = lock.withLock {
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
                s.sim.gameOver?.let { endSession(s, it); return }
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
                    tg.send(chat, it, "🧑‍✈️ ${s.sim.initialCall(p, s.info)}", buttons = planeButtons(p))
                }
            }
            is Event.Changed -> {
                val t = p.topicId
                when (e.to) {
                    Phase.ESTABLISHED -> t?.let { tg.send(chat, it, "🧑‍✈️ ${Phrase.callsign(p)}, established localiser ${p.fsm.rwy?.id?.let(Phrase::runway)}", buttons = planeButtons(p)) }
                    Phase.GO_AROUND -> if (e.from != Phase.ESTABLISHED && e.from != Phase.ON_GLIDESLOPE || p.fsm.goAroundReason != "ATC instruction")
                        t?.let { tg.send(chat, it, "🧑‍✈️ ${Phrase.callsign(p)}, going around, ${p.fsm.goAroundReason} (−5)", buttons = planeButtons(p)) }
                    Phase.VECTORED, Phase.DIRECT, Phase.CLEARED, Phase.INTERCEPTING -> if (e.from == Phase.TCAS_RA)
                        t?.let { tg.send(chat, it, "🧑‍✈️ ${Phrase.callsign(p)}, clear of conflict, returning to ${Phrase.level(p.cmdAlt)}", buttons = planeButtons(p)) }
                        else if (e.to == Phase.VECTORED && e.from == Phase.ON_STAR && p.lastAtcAt < s.sim.simTime)
                            t?.let { tg.send(chat, it, "🧑‍✈️ ${Phrase.callsign(p)}, end of STAR, ${Phrase.heading(p.hdg)}, request vectors", buttons = planeButtons(p)) }
                        else if (e.to == Phase.VECTORED && e.from == Phase.GO_AROUND) t?.let { tg.send(chat, it, "🧑‍✈️ ${Phrase.callsign(p)}, missed approach completed, maintaining ${Phrase.level(p.cmdAlt)}, ${Phrase.heading(p.cmdHdg)}, request vectors", buttons = planeButtons(p)) }
                    Phase.TCAS_RA -> t?.let { tg.send(chat, it, "🚨 ${Phrase.callsign(p)}, TCAS RA") }
                    Phase.LANDED -> retire(p, "🛬 Landed ${p.fsm.rwy?.id} (${if (e.from == Phase.HANDED_OFF) "+10" else "+5, no handoff"})")
                    Phase.LEFT_SECTOR -> retire(p, "↗️ Left the sector (−10)")
                    else -> {}
                }
            }
            is Event.Collision -> {}
            is Event.PilotCall -> p.topicId?.let {
                tg.send(chat, it, (if (e.text.startsWith("PAN") || e.text.startsWith("MAYDAY")) "🆘 " else "🧑‍✈️ ") + e.text, buttons = planeButtons(p))
            }
            is Event.Wake -> p.topicId?.let { tg.send(chat, it, "🌀 Wake spacing %.1f NM behind ${e.leader.callsign}, need %.0f (−3)".format(e.gapNm, e.requiredNm)) }
            is Event.SepLoss -> { for (q in listOf(p, e.other)) q.topicId?.let { tg.send(chat, it, "⚠️ Separation lost with ${if (q === p) e.other.callsign else p.callsign} (−5)") } }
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

    private suspend fun setSpeed(arg: String, thread: Long?): Unit = lock.withLock {
        val s = session ?: run { tg.send(chat, thread, "No session — /start"); return }
        val v = arg.toIntOrNull()
        if (v !in setOf(1, 2, 4)) { tg.send(chat, thread, "Usage: /speed 1|2|4"); return }
        s.speed = v!!
        tg.send(chat, thread, "Sim speed x$v")
    }

    private suspend fun stop(): Unit = lock.withLock {
        val s = session ?: run { tg.send(chat, null, "No session running."); return }
        endSession(s, null)
    }

    /** Must be called under lock. */
    private suspend fun endSession(s: Session, reason: String?) {
        session = null
        for (p in s.sim.planes) p.topicId?.let { if (!p.phase.terminal || p.phase == Phase.COLLIDED) { tg.closeTopic(chat, it); tg.deleteTopic(chat, it) } }
        renderScope(s)
        tg.closeTopic(chat, s.scopeTopic)
        tg.send(chat, null, (reason?.let { "$it — GAME OVER.\n" } ?: "") + "Approach closed. Final score ${s.sim.score}, ${s.sim.landed} landed.")
        s.job?.cancel() // last: endSession may run inside this job
    }
}

val HELP = """
<b>KUL Approach — commands</b> (type in a plane's topic, or "MAS123 …" in Scope)
<code>H270</code> heading · <code>L270</code>/<code>R270</code> turn left/right
<code>A50</code> 5000 ft · <code>FL120</code> flight level · <code>S210</code> speed
<code>DCT VKL</code> direct to a fix · <code>ILS 32L</code>/<code>ILS 32R</code> cleared approach
<code>GA</code> go around · <code>HO</code> hand off to tower (once established) · <code>RS</code> resume the STAR
Full phrases work too: <i>Malaysian one two tree, turn left heading two seven zero, descend four thousand feet</i>
Several per line: <code>H300 A40 S200</code>
/start · /stop · /speed 1|2|4
Score: landing +10 (+5 without handoff), handoff +2, separation loss −5, wake spacing −3, go-around −5, leaving the sector −10. Separation 3 NM / 1000 ft; wake on final 4 NM heavy→heavy, 5 NM heavy→medium, else 3.
TCAS RAs override you until clear of conflict. A landed plane occupies its runway ~55 s. A collision ends the session.
""".trimIndent()

fun main() {
    val token = System.getenv("TELEGRAM_BOT_TOKEN") ?: error("TELEGRAM_BOT_TOKEN not set")
    val chat = System.getenv("ALLOWED_CHAT_ID")?.toLong() ?: 428985392L
    runBlocking { Bot(Telegram(token), chat, Airspace.load()).run() }
}
