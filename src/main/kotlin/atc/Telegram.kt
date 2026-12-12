package atc

import dev.inmo.tgbotapi.bot.TelegramBot
import dev.inmo.tgbotapi.extensions.api.answers.answer
import dev.inmo.tgbotapi.extensions.api.chat.forum.closeForumTopic
import dev.inmo.tgbotapi.extensions.api.chat.forum.createForumTopic
import dev.inmo.tgbotapi.extensions.api.chat.forum.deleteForumTopic
import dev.inmo.tgbotapi.extensions.api.chat.forum.editForumTopic
import dev.inmo.tgbotapi.extensions.api.edit.text.editMessageText
import dev.inmo.tgbotapi.extensions.api.send.sendTextMessage
import dev.inmo.tgbotapi.extensions.api.telegramBot
import dev.inmo.tgbotapi.extensions.utils.types.buttons.dataButton
import dev.inmo.tgbotapi.extensions.utils.types.buttons.inlineKeyboard
import dev.inmo.tgbotapi.extensions.utils.updates.retrieving.longPollingFlow
import dev.inmo.tgbotapi.types.ChatId
import dev.inmo.tgbotapi.types.MessageId
import dev.inmo.tgbotapi.types.MessageThreadId
import dev.inmo.tgbotapi.types.RawChatId
import dev.inmo.tgbotapi.types.buttons.InlineKeyboardMarkup
import dev.inmo.tgbotapi.types.message.HTMLParseMode
import dev.inmo.tgbotapi.types.queries.callback.CallbackQuery
import dev.inmo.tgbotapi.types.update.abstracts.Update
import dev.inmo.tgbotapi.utils.RGBColor
import dev.inmo.tgbotapi.utils.row
import kotlinx.coroutines.flow.Flow
import org.slf4j.LoggerFactory

/** One inline button: label + callback data. */
data class Btn(val text: String, val data: String)

/** Thin wrapper over ktgbotapi with the handful of calls this bot uses; every call logs and swallows errors. */
class Telegram(token: String) {
    private val log = LoggerFactory.getLogger("tg")
    val bot: TelegramBot = telegramBot(token)

    private suspend fun <T> safe(what: String, block: suspend TelegramBot.() -> T): T? =
        runCatching { bot.block() }.onFailure {
            if (it.message?.contains("message is not modified") != true) log.warn("$what failed: ${it.message}")
        }.getOrNull()

    private fun keyboard(rows: List<List<Btn>>): InlineKeyboardMarkup = inlineKeyboard {
        for (r in rows) row { for (b in r) dataButton(b.text, b.data) }
    }

    suspend fun send(chat: Long, thread: Long?, text: String, html: Boolean = false, buttons: List<List<Btn>>? = null): Long? =
        safe("sendMessage") {
            sendTextMessage(
                chatId = ChatId(RawChatId(chat)),
                text = text,
                parseMode = if (html) HTMLParseMode else null,
                threadId = thread?.let(::MessageThreadId),
                replyMarkup = buttons?.let(::keyboard),
            ).messageId.long
        }

    suspend fun edit(chat: Long, msg: Long, text: String, html: Boolean = false) =
        safe("editMessageText") {
            editMessageText(ChatId(RawChatId(chat)), MessageId(msg), text, parseMode = if (html) HTMLParseMode else null)
        }

    /** Telegram only accepts its six preset topic colours; this is the blue one. */
    suspend fun createTopic(chat: Long, name: String): Long? =
        safe("createForumTopic") { createForumTopic(ChatId(RawChatId(chat)), name, RGBColor(0x6FB9F0)).messageThreadId.long }

    suspend fun editTopic(chat: Long, thread: Long, name: String) =
        safe("editForumTopic") { editForumTopic(ChatId(RawChatId(chat)), MessageThreadId(thread), name = name) }

    suspend fun closeTopic(chat: Long, thread: Long) =
        safe("closeForumTopic") { closeForumTopic(ChatId(RawChatId(chat)), MessageThreadId(thread)) }

    suspend fun deleteTopic(chat: Long, thread: Long) =
        safe("deleteForumTopic") { deleteForumTopic(ChatId(RawChatId(chat)), MessageThreadId(thread)) }

    suspend fun answerCallback(q: CallbackQuery, text: String? = null) = safe("answerCallbackQuery") { answer(q, text) }

    fun updates(): Flow<Update> = bot.longPollingFlow(timeoutSeconds = 30, allowedUpdates = listOf("message", "callback_query"))
}
