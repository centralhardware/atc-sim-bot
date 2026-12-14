package atc

import kotlinx.coroutines.*
import kotlin.random.Random

/**
 * One sim per browser, keyed by the client's session id. A session with no open connection for [idleMs] is dropped;
 * at most [max] sessions exist, so the public site cannot be overloaded.
 */
class Sessions(
    private val parent: CoroutineScope,
    private val air: Airspace,
    val max: Int = 20,
    val idleMs: Long = 10 * 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Where running sessions are saved, so a restart doesn't lose them (null = not saved). */
    private val store: SessionStore? = null,
    private val newGame: (CoroutineScope, String) -> Game = { scope, sid -> Game(air, scope, speech = CachedSpeech.shared, store = store, sid = sid) },
) {
    private class Entry(val game: Game, val scope: CoroutineScope, var connections: Int = 0, var lastSeen: Long)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized fun attach(sid: String): Game? {
        val e = entries[sid] ?: run {
            if (entries.size >= max) return null
            val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
            Entry(newGame(scope, sid), scope, lastSeen = clock()).also { entries[sid] = it }
        }
        e.connections++
        e.lastSeen = clock()
        return e.game
    }

    @Synchronized fun detach(sid: String) {
        val e = entries[sid] ?: return
        e.connections = (e.connections - 1).coerceAtLeast(0)
        e.lastSeen = clock()
    }

    /** Drops idle sessions; returns how many. */
    @Synchronized fun reap(): Int {
        val now = clock()
        val dead = entries.filter { (_, e) -> e.connections == 0 && now - e.lastSeen > idleMs }
        dead.forEach { (sid, e) -> e.scope.cancel(); entries.remove(sid) }
        return dead.size
    }

    @Synchronized fun count() = entries.size

    fun startReaper() = parent.launch { while (isActive) { delay(60_000); reap() } }
}
