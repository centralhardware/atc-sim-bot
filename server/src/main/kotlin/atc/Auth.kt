package atc

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A logged-in Telegram user, as kept in the session cookie. */
@Serializable
data class TgUser(val id: Long, val name: String, val username: String = "", val exp: Long = 0)

/** What GET /auth/me answers: the bot for the login button, and who is logged in (null: nobody). */
@Serializable
data class AuthInfo(val bot: String, val botId: Long, val user: TgUser? = null)

const val AUTH_COOKIE = "atc_auth"

/**
 * Optional login with the Telegram Login Widget (TG_BOT_USERNAME + TG_BOT_TOKEN; off when either is unset).
 * The widget's data is checked by HMAC-SHA256 keyed with SHA-256(bot token); the session cookie is signed with
 * SESSION_SECRET, or with a key derived from the token when that is unset.
 */
class TelegramAuth(val bot: String, private val token: String, secret: String? = null, private val clock: () -> Long = System::currentTimeMillis) {
    val botId: Long = token.substringBefore(':').toLongOrNull() ?: 0
    private val widgetKey = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
    private val cookieKey = secret?.takeIf { it.isNotBlank() }?.toByteArray() ?: hmac("atc-sim session cookie".toByteArray(), token.toByteArray())

    /** The user, if [fields] (the widget's callback object) is signed by the bot and at most a day old. */
    fun verify(fields: Map<String, String>): TgUser? {
        val hash = fields["hash"] ?: return null
        val check = fields.filterKeys { it != "hash" }.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
        val want = hmac(widgetKey, check.toByteArray()).joinToString("") { "%02x".format(it) }
        if (!MessageDigest.isEqual(want.toByteArray(), hash.lowercase().toByteArray())) return null
        val authDate = fields["auth_date"]?.toLongOrNull() ?: return null
        val now = clock() / 1000
        if (now - authDate > MAX_AUTH_AGE_S || authDate - now > 300) return null
        val id = fields["id"]?.toLongOrNull()?.takeIf { it != 0L } ?: return null
        val name = listOfNotNull(fields["first_name"], fields["last_name"]).joinToString(" ").trim().take(64)
        return TgUser(id, name, fields["username"].orEmpty().take(32), exp = now + COOKIE_AGE_S)
    }

    fun cookieValue(u: TgUser): String {
        val body = b64.encodeToString(Json.encodeToString(TgUser.serializer(), u).toByteArray())
        return "$body.${b64.encodeToString(hmac(cookieKey, body.toByteArray()))}"
    }

    /** The user in a cookie this server signed and that has not expired; null for anything else. */
    fun read(value: String?): TgUser? {
        val (body, sig) = value?.split('.')?.takeIf { it.size == 2 } ?: return null
        val got = runCatching { Base64.getUrlDecoder().decode(sig) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(hmac(cookieKey, body.toByteArray()), got)) return null
        val u = runCatching { Json.decodeFromString(TgUser.serializer(), String(Base64.getUrlDecoder().decode(body))) }.getOrNull() ?: return null
        return u.takeIf { it.exp > clock() / 1000 && it.id != 0L }
    }

    /** The logged-in user's id, 0 when nobody is. */
    fun userId(call: ApplicationCall): Long = read(call.request.cookies[AUTH_COOKIE])?.id ?: 0

    companion object {
        const val MAX_AUTH_AGE_S = 24 * 3600L
        const val COOKIE_AGE_S = 30 * 24 * 3600L
        private val b64 = Base64.getUrlEncoder().withoutPadding()
        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        fun fromEnv(): TelegramAuth? {
            val bot = System.getenv("TG_BOT_USERNAME")?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() } ?: return null
            val token = System.getenv("TG_BOT_TOKEN")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return TelegramAuth(bot, token, System.getenv("SESSION_SECRET"))
        }
    }
}

private val authJson = Json { encodeDefaults = true }

/** Behind Traefik the app sees plain HTTP, so the cookie is written by hand (Ktor refuses Secure cookies there). */
private fun ApplicationCall.setAuthCookie(value: String, maxAge: Long) =
    response.headers.append(HttpHeaders.SetCookie, "$AUTH_COOKIE=$value; Path=/; Max-Age=$maxAge; HttpOnly; Secure; SameSite=Lax")

/**
 * POST /auth/telegram?sid= (the widget's user object as JSON; on success this browser's sessions become the user's),
 * GET /auth/me, POST /auth/logout. All 404 when login is off.
 */
fun Route.authRoutes(auth: TelegramAuth?, store: () -> HistoryStore?) {
    if (auth == null) return
    post("/auth/telegram") {
        val obj = runCatching { Json.parseToJsonElement(call.receiveText()).jsonObject }.getOrNull()
            ?: return@post call.respond(HttpStatusCode.BadRequest)
        val fields = obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { k to it.content } }.toMap()
        val user = auth.verify(fields) ?: return@post call.respond(HttpStatusCode.Unauthorized)
        call.request.queryParameters["sid"]?.takeIf { SID_RE.matches(it) }?.let { sid ->
            store()?.let { st -> withContext(Dispatchers.IO) { runCatching { st.attach(sid, user.id) } } }
        }
        call.setAuthCookie(auth.cookieValue(user), TelegramAuth.COOKIE_AGE_S)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(authJson.encodeToString(AuthInfo.serializer(), AuthInfo(auth.bot, auth.botId, user)), ContentType.Application.Json)
    }
    get("/auth/me") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val info = AuthInfo(auth.bot, auth.botId, auth.read(call.request.cookies[AUTH_COOKIE]))
        call.respondText(authJson.encodeToString(AuthInfo.serializer(), info), ContentType.Application.Json)
    }
    post("/auth/logout") {
        call.setAuthCookie("", 0)
        call.respond(HttpStatusCode.NoContent)
    }
}
