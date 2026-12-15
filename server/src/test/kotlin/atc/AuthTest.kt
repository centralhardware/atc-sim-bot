package atc

import atc.protocol.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*

/** Telegram login: the widget's signature, the session cookie, and who may see which session. */
class AuthTest {
    private val token = "123456:test-token-not-real"
    private val now = 1_765_800_000_000L
    private val auth = TelegramAuth("atc_test_bot", token, clock = { now })
    private val air = Airspace.load()

    /** Signs [fields] the way Telegram does. */
    private fun signed(fields: Map<String, String>, key: String = token): Map<String, String> {
        val check = fields.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
        val secret = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }.doFinal(check.toByteArray())
        return fields + ("hash" to mac.joinToString("") { "%02x".format(it) })
    }

    private fun widget(id: Long, ageS: Long = 60) =
        signed(mapOf("id" to "$id", "first_name" to "Ann", "username" to "ann$id", "auth_date" to "${now / 1000 - ageS}"))

    @Test fun aValidHashLogsIn() {
        val u = auth.verify(widget(42))!!
        assertEquals(42, u.id); assertEquals("Ann", u.name); assertEquals("ann42", u.username)
    }

    @Test fun aWrongHashIsRefused() {
        assertNull(auth.verify(widget(42) + ("first_name" to "Bob")), "changed field")
        assertNull(auth.verify(signed(mapOf("id" to "42", "auth_date" to "${now / 1000}"), key = "999:other-bot")), "another bot")
        assertNull(auth.verify(widget(42) - "hash"), "no hash")
    }

    @Test fun anOldAuthDateIsRefused() {
        assertNotNull(auth.verify(widget(42, ageS = TelegramAuth.MAX_AUTH_AGE_S - 10)))
        assertNull(auth.verify(widget(42, ageS = TelegramAuth.MAX_AUTH_AGE_S + 10)))
    }

    @Test fun aTamperedCookieIsRefused() {
        val c = auth.cookieValue(TgUser(42, "Ann", exp = now / 1000 + 3600))
        assertEquals(42, auth.read(c)!!.id)
        val (body, sig) = c.split('.')
        val forged = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(Json.encodeToString(TgUser.serializer(), TgUser(7, "Eve", exp = now / 1000 + 3600)).toByteArray())
        assertNull(auth.read("$forged.$sig"), "other user, old signature")
        assertNull(auth.read("$body.${sig.dropLast(2)}AA"), "bad signature")
        assertNull(auth.read(TelegramAuth("atc_test_bot", "999:other").cookieValue(TgUser(42, "Ann", exp = now / 1000 + 3600))), "other key")
        assertNull(auth.read(auth.cookieValue(TgUser(42, "Ann", exp = now / 1000 - 1))), "expired")
        assertNull(auth.read("junk"))
    }

    private fun ApplicationTestBuilder.app(store: HistoryStore) = application {
        module(air, speech = { null }, history = { store }, build = BUILD_ID, auth = auth)
    }

    private fun upload(sessionId: String) = UploadDto(SessionMetaDto(sessionId, BUILD_ID, "quiet", "approach", timed = false, seed = null, rngSeed = 1,
        startedAt = now - 60_000, durationS = 30.0, score = 1, grade = "", cmdLog = ""))

    private suspend fun ApplicationTestBuilder.login(id: Long, sid: String): String {
        val r = client.post("/auth/telegram?sid=$sid") { setBody(JsonObject(widget(id).mapValues { JsonPrimitive(it.value) }).toString()) }
        assertEquals(HttpStatusCode.OK, r.status)
        val set = r.headers[HttpHeaders.SetCookie]!!
        assertTrue("HttpOnly" in set && "Secure" in set && "SameSite=Lax" in set, set)
        return set.substringBefore(';')
    }

    @Test fun loginAttachesTheBrowsersSessionsAndKeepsOthersOut() = testApplication {
        val store = MemoryHistory(); app(store)
        val sidA = "browser-aaaa1111"; val sidB = "browser-bbbb2222"
        val s1 = "0f8fad5b-d9cb-469f-a165-70867728950e"; val s2 = "0f8fad5b-d9cb-469f-a165-70867728950f"
        fun body(id: String) = HistoryJson.encodeToString(UploadDto.serializer(), upload(id))
        assertEquals(HttpStatusCode.NoContent, client.post("/sessions/$s1?sid=$sidA") { setBody(body(s1)) }.status)

        assertEquals(HttpStatusCode.Unauthorized, client.post("/auth/telegram?sid=$sidA") {
            setBody(JsonObject((widget(42) + ("id" to "43")).mapValues { JsonPrimitive(it.value) }).toString()) }.status)
        val ann = login(42, sidA)
        assertEquals(42, store.userOf(s1).toInt(), "attached on login")
        val me = Json.parseToJsonElement(client.get("/auth/me") { header(HttpHeaders.Cookie, ann) }.bodyAsText()).jsonObject
        assertEquals("42", me["user"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, Json.parseToJsonElement(client.get("/auth/me").bodyAsText()).jsonObject["user"] ?: JsonNull)

        // from another browser, logged in, Ann sees and continues her sessions; a new one becomes hers
        suspend fun list(cookie: String?, sid: String) = HistoryJson.decodeFromString(ListSerializer(SessionMetaDto.serializer()),
            client.get("/sessions?sid=$sid") { cookie?.let { header(HttpHeaders.Cookie, it) } }.bodyAsText()).map { it.sessionId }
        assertEquals(listOf(s1), list(ann, sidB))
        assertEquals(HttpStatusCode.NoContent, client.post("/sessions/$s2?sid=$sidB") { header(HttpHeaders.Cookie, ann); setBody(body(s2)) }.status)
        assertEquals(42L, store.userOf(s2))
        assertEquals(HttpStatusCode.OK, client.get("/sessions/$s1?sid=$sidB") { header(HttpHeaders.Cookie, ann) }.status)

        // the browser that recorded s1 no longer reads it without the login, nor does another user
        val bob = login(77, "browser-cccc3333")
        assertEquals(emptyList<String>(), list(bob, sidA))
        assertEquals(HttpStatusCode.NotFound, client.get("/sessions/$s1?sid=$sidA") { header(HttpHeaders.Cookie, bob) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/sessions/$s1?sid=$sidA") { header(HttpHeaders.Cookie, bob); setBody(body(s1)) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/sessions/$s1?sid=$sidA").status)
        assertEquals(emptyList<String>(), list(null, sidA))

        val out = client.post("/auth/logout") { header(HttpHeaders.Cookie, ann) }
        assertEquals(HttpStatusCode.NoContent, out.status)
        assertTrue("Max-Age=0" in out.headers[HttpHeaders.SetCookie]!!)
    }

    @Test fun loginIsOffWithoutTheBot() = testApplication {
        application { module(air, speech = { null }, history = { MemoryHistory() }, build = BUILD_ID, auth = null) }
        assertEquals(HttpStatusCode.NotFound, client.get("/auth/me").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/auth/telegram") { setBody("{}") }.status)
    }
}
