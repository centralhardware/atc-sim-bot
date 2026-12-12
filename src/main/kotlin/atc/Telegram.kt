package atc

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/** Minimal raw Bot API client: just the calls this bot needs. */
class Telegram(token: String) {
    private val log = LoggerFactory.getLogger("tg")
    private val base = "https://api.telegram.org/bot$token/"
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 60_000 }
    }

    suspend fun call(method: String, body: JsonObject): JsonElement? {
        val resp = http.post(base + method) {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val json = Json.parseToJsonElement(resp.bodyAsText()).jsonObject
        if (json["ok"]?.jsonPrimitive?.boolean != true) {
            val desc = json["description"]?.jsonPrimitive?.content
            if (desc?.contains("message is not modified") != true) log.warn("$method failed: $desc")
            return null
        }
        return json["result"]
    }

    /** Fire-and-forget variant: logs and swallows network errors. */
    suspend fun safe(method: String, body: JsonObject): JsonElement? =
        runCatching { call(method, body) }.onFailure { log.warn("$method error: ${it.message}") }.getOrNull()

    suspend fun send(chat: Long, thread: Long?, text: String, html: Boolean = false, buttons: JsonArray? = null): Long? =
        safe("sendMessage", buildJsonObject {
            put("chat_id", chat)
            thread?.let { put("message_thread_id", it) }
            put("text", text)
            if (html) put("parse_mode", "HTML")
            buttons?.let { put("reply_markup", buildJsonObject { put("inline_keyboard", it) }) }
        })?.jsonObject?.get("message_id")?.jsonPrimitive?.long

    suspend fun edit(chat: Long, msg: Long, text: String, html: Boolean = false) =
        safe("editMessageText", buildJsonObject {
            put("chat_id", chat); put("message_id", msg); put("text", text)
            if (html) put("parse_mode", "HTML")
        })

    suspend fun createTopic(chat: Long, name: String): Long? =
        safe("createForumTopic", buildJsonObject { put("chat_id", chat); put("name", name) })
            ?.jsonObject?.get("message_thread_id")?.jsonPrimitive?.long

    suspend fun editTopic(chat: Long, thread: Long, name: String) =
        safe("editForumTopic", buildJsonObject { put("chat_id", chat); put("message_thread_id", thread); put("name", name) })

    suspend fun closeTopic(chat: Long, thread: Long) =
        safe("closeForumTopic", buildJsonObject { put("chat_id", chat); put("message_thread_id", thread) })

    suspend fun deleteTopic(chat: Long, thread: Long) =
        safe("deleteForumTopic", buildJsonObject { put("chat_id", chat); put("message_thread_id", thread) })

    suspend fun answerCallback(id: String, text: String? = null) =
        safe("answerCallbackQuery", buildJsonObject { put("callback_query_id", id); text?.let { put("text", it) } })

    suspend fun updates(offset: Long): JsonArray =
        call("getUpdates", buildJsonObject {
            put("offset", offset); put("timeout", 30)
            put("allowed_updates", buildJsonArray { add("message"); add("callback_query") })
        })?.jsonArray ?: JsonArray(emptyList())
}

fun button(text: String, data: String) = buildJsonObject { put("text", text); put("callback_data", data) }
