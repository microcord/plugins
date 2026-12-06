package dev.mantikafasi.manticord.translate

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import com.discord.R
import com.discord.models.message.Message
import com.discord.stores.StoreStream
import com.discord.utilities.color.ColorCompat
import com.discord.utilities.textprocessing.MessageTextRenderer
import com.discord.utilities.view.text.SimpleDraweeSpanTextView
import com.discord.widgets.chat.list.entries.ForwardedMessageEntry
import dev.mantikafasi.manticord.plugins.api.ManticordPlugin
import dev.mantikafasi.manticord.plugins.api.PluginContextMenuContext
import dev.mantikafasi.manticord.plugins.api.PluginContextMenuSurface
import dev.mantikafasi.manticord.plugins.api.PluginMessageContext
import dev.mantikafasi.manticord.plugins.api.PluginScope
import dev.mantikafasi.manticord.plugins.api.pluginAsyncSlashCommand
import dev.mantikafasi.manticord.plugins.api.pluginContextMenuItem
import dev.mantikafasi.manticord.plugins.api.pluginMessageDecorator
import dev.mantikafasi.manticord.plugins.api.pluginSettings
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import org.json.JSONArray
import rx.Completable
import rx.Observable
import rx.schedulers.Schedulers

/**
 * Translates a message in place from its long-press menu or automatically, and adds `/translate` to
 * send translated text. A port of Tyman's Aliucord Translate plugin (CC BY-NC-SA 4.0).
 */
class TranslatePlugin : ManticordPlugin {
    private lateinit var scope: PluginScope

    /**
     * [message] is what was translated (a forward's snapshot, or the message itself); the translation
     * is rendered as a copy of it, so server emoji, mentions and markdown keep working.
     */
    private class Translation(
        val source: String,
        val message: Message?,
        val text: String,
        val from: String,
        val to: String,
        val forwarded: Boolean,
    ) {
        /** Already in the target language. Google reports Traditional Chinese as English, so compare text. */
        val unchanged = normalize(text) == normalize(source)
        @Volatile var showingOriginal = false
    }

    /** By message ID; capped, oldest first. Written on IO threads and read while binding rows. */
    private val translations = object : LinkedHashMap<Long, Translation>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Translation>) = size > 500
    }

    /** Messages queued for automatic translation; guarded by [translations]. */
    private val pending = HashSet<Long>()

    /** One request at a time, so a screen of new messages does not burst into Google's rate limit. */
    private val autoScheduler = Schedulers.from(Executors.newSingleThreadExecutor())
    @Volatile private var autoPausedUntil = 0L

    override val settingsSchema = pluginSettings {
        section("Translate")
        choice(
            LANGUAGE, "Translate to", default = "en", options = LANGUAGES.map { (code, name) -> code to name },
            description = "Language messages are translated into",
        )
        toggle(
            AUTO, "Translate automatically",
            "Translate other people's messages as they appear. Show Original switches a message back.",
        )
    }

    override fun start(scope: PluginScope): Completable = Completable.fromAction {
        this.scope = scope
        val ui = scope.ui

        ui.registerContextMenuItem(pluginContextMenuItem(
            "translate", "Translate Message", PluginContextMenuSurface.MESSAGE, onClick = ::translateMessage,
        ) {
            isVisible = { context -> translation(context)?.let { it.showingOriginal || it.unchanged } != false }
        })
        ui.registerContextMenuItem(pluginContextMenuItem(
            "show_original", "Show Original", PluginContextMenuSurface.MESSAGE, onClick = { context ->
                translation(context)?.showingOriginal = true
                scope.ui.refreshMessages()
            },
        ) {
            isVisible = { context -> translation(context)?.let { !it.showingOriginal && !it.unchanged } == true }
        })

        ui.registerMessageDecorator(pluginMessageDecorator("translated", decorate = { views, message ->
            val translation = synchronized(translations) { translations[message.messageId] }
            val forwarded = views.content.id == R.id.forwarded_message_content
            // An edit invalidates the translation; it is translated again (automatically or on request).
            if (translation == null || translation.source != message.content || translation.forwarded != forwarded) {
                if (scope.settings.getBoolean(AUTO)) queueAutomatic(message)
                return@pluginMessageDecorator
            }
            if (translation.showingOriginal || translation.unchanged) return@pluginMessageDecorator
            val view = views.content as? SimpleDraweeSpanTextView
            val rendered = if (view != null && translation.message != null) {
                MessageTextRenderer.render(translation.message.copy(content = translation.text), view).text
            } else {
                null
            }
            val text = rendered ?: SpannableStringBuilder(translation.text)
            val start = text.length
            val label = if (translation.from == translation.to) translation.to else "${translation.from} → ${translation.to}"
            text.append("  (translated: $label)")
            text.setSpan(RelativeSizeSpan(0.75f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val muted = ColorCompat.getThemedColor(views.content.context, R.attr.colorTextMuted)
            text.setSpan(ForegroundColorSpan(muted), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (view != null && rendered != null) view.setDraweeSpanStringBuilder(rendered) else views.content.text = text
        }))

        ui.registerSlashCommand(pluginAsyncSlashCommand(
            "translate", "translate", "Translates text, and sends it unless send is false",
            execute = { context, respond ->
                val arguments = context.arguments
                val result = translate(
                    arguments["text"] as String,
                    from = languageCode(arguments["from"]) ?: "auto",
                    to = languageCode(arguments["to"]) ?: language(),
                )
                if (arguments["send"] == false) {
                    scope.runOnMainThread { scope.dialogs.alert("Translation", result.text) }
                    respond(null)
                } else {
                    respond(result.text)
                }
            },
        ) {
            string("text", "The text to translate", required = true)
            // Offered as a list rather than typed codes; typing filters it by name or code.
            string("to", "Language to translate to (default: the one in settings)", choices = LANGUAGE_CHOICES.keys.toList())
            string("from", "Language to translate from (default: detected)", choices = LANGUAGE_CHOICES.keys.toList())
            boolean("send", "Send the translation (default true)")
        })
    }

    private fun translation(context: PluginContextMenuContext): Translation? =
        context.messageId?.let { synchronized(translations) { translations[it] } }

    /** The text a menu action or automatic translation works on: a forward's snapshot, or the message. */
    private fun source(channelId: Long?, messageId: Long): Pair<Message, Boolean>? {
        val message = channelId?.let { StoreStream.getMessages().getMessage(it, messageId) } ?: return null
        val snapshot = ForwardedMessageEntry.resolve(message).firstOrNull()?.message
            ?.takeIf { !it.content.isNullOrBlank() }
        return (snapshot ?: message) to (snapshot != null)
    }

    private fun translateMessage(context: PluginContextMenuContext) {
        val messageId = context.messageId ?: return
        val existing = translation(context)
        val (message, forwarded) = source(context.channelId, messageId) ?: (null to false)
        val content = message?.content
        if (existing != null && existing.source == content && existing.forwarded == forwarded) {
            if (existing.unchanged) return alreadyTranslated(existing)
            existing.showingOriginal = false
            scope.ui.refreshMessages()
            return
        }
        if (content.isNullOrBlank()) {
            scope.dialogs.alert("Translate", "This message has no text to translate.")
            return
        }
        Observable.fromCallable { translate(content, "auto", language(), message, forwarded) }
            .subscribeOn(Schedulers.io())
            .subscribe({ translation ->
                synchronized(translations) { translations[messageId] = translation }
                if (translation.unchanged) scope.runOnMainThread { alreadyTranslated(translation) } else scope.ui.refreshMessages()
            }, { error ->
                scope.runOnMainThread { scope.dialogs.alert("Translate", error.message ?: "Translation failed") }
            })
    }

    private fun alreadyTranslated(translation: Translation) =
        scope.dialogs.alert("Translate", "This message is already in ${LANGUAGES[translation.to] ?: translation.to}.")

    /** Called while binding rows: only cheap checks here, the request runs on [autoScheduler]. */
    private fun queueAutomatic(context: PluginMessageContext) {
        val content = context.content
        if (System.currentTimeMillis() < autoPausedUntil || !hasWords(content)) return
        if (context.authorId == StoreStream.getUsers().getMe().id) return
        val messageId = context.messageId
        if (!synchronized(translations) { pending.add(messageId) }) return
        Observable.fromCallable {
            val (message, forwarded) = source(context.channelId, messageId) ?: (null to false)
            translate(content, "auto", language(), message?.takeIf { it.content == content }, forwarded)
        }
            .subscribeOn(autoScheduler)
            .subscribe({ translation ->
                synchronized(translations) {
                    pending.remove(messageId)
                    translations[messageId] = translation
                }
                if (!translation.unchanged) scope.ui.refreshMessages()
            }, { error ->
                // Left out of the cache, so the message is retried once it is bound again.
                synchronized(translations) { pending.remove(messageId) }
                if (error is RateLimited) autoPausedUntil = System.currentTimeMillis() + RATE_LIMIT_PAUSE_MS
            })
    }

    private fun language() = scope.settings.getString(LANGUAGE, "en")

    /** A picked "English (en)" choice as its code; null when the option was left out. */
    private fun languageCode(choice: Any?) = (choice as String?)?.let { LANGUAGE_CHOICES[it] ?: it.ifBlank { null } }

    /**
     * Google Translate's free endpoint, as the original plugin uses. Blocks; call off the main thread.
     *
     * The text goes in a POST body: in the query string a CJK character costs nine bytes and an emoji
     * twelve, so a long Chinese message overflowed the URL limit and Google answered HTTP 400.
     */
    private fun translate(
        text: String,
        from: String,
        to: String,
        message: Message? = null,
        forwarded: Boolean = false,
    ): Translation {
        val query = "client=gtx&dt=t&ie=UTF-8&oe=UTF-8&sl=${encode(from)}&tl=${encode(to)}"
        val connection = URL("https://translate.googleapis.com/translate_a/single?$query").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            connection.outputStream.use { it.write("q=${encode(text)}".toByteArray(Charsets.UTF_8)) }
            when (val code = connection.responseCode) {
                200 -> Unit
                429 -> throw RateLimited()
                else -> error("Google Translate returned HTTP $code")
            }
            val json = JSONArray(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val sections = json.getJSONArray(0)
            val translated = buildString {
                for (i in 0 until sections.length()) append(sections.getJSONArray(i).optString(0))
            }
            return Translation(text, message, repairMarkup(translated), json.optString(2, from), to, forwarded)
        } finally {
            connection.disconnect()
        }
    }

    private class RateLimited : RuntimeException("Google Translate's rate limit was reached. Try again later.")

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    internal companion object {
        const val LANGUAGE = "language"
        const val AUTO = "auto_translate"
        const val RATE_LIMIT_PAUSE_MS = 5 * 60_000L

        private val CUSTOM_EMOJI = Regex("<\\s*(a?)\\s*:\\s*(\\w+)\\s*:\\s*(\\d+)\\s*>")
        private val MENTION = Regex("<\\s*([@#])\\s*([!&]?)\\s*(\\d+)\\s*>")
        private val TIMESTAMP = Regex("<\\s*t\\s*:\\s*(-?\\d+)\\s*(:\\s*[tTdDfFR])?\\s*>")
        private val MARKUP = Regex("<a?:\\w+:\\d+>|<[@#][!&]?\\d+>|<t:-?\\d+(:[tTdDfFR])?>|https?://\\S+")
        private val WHITESPACE = Regex("\\s+")

        /**
         * Some target languages (Cantonese, for one) space out Discord's markup, which would leave
         * `< : name : id >` in place of the server emoji. Puts the tokens back together.
         */
        fun repairMarkup(text: String) = text
            .replace(CUSTOM_EMOJI) { "<${it.groupValues[1]}:${it.groupValues[2]}:${it.groupValues[3]}>" }
            .replace(MENTION) { "<${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}>" }
            .replace(TIMESTAMP) { "<t:${it.groupValues[1]}${it.groupValues[2].replace(" ", "")}>" }

        /** Whether anything is left to translate once emoji, mentions and links are taken out. */
        fun hasWords(content: String) = content.replace(MARKUP, "").any(Char::isLetter)

        fun normalize(text: String) = text.replace(WHITESPACE, " ").trim().lowercase()
    }
}

class TranslateDiscoveryService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
