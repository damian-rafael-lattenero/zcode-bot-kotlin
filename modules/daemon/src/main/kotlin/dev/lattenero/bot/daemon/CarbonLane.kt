package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.CarbonCard
import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.CarbonPages
import dev.lattenero.bot.channel.CarbonText
import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.contracts.PyText
import dev.lattenero.bot.contracts.ShadowDecision
import dev.lattenero.bot.daemon.send.SendLeg
import dev.lattenero.bot.transport.messageIdOf
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

private val logger = KotlinLogging.logger {}

/** What one upload attempt answered. */
private sealed interface Uploaded {
    /** The wire accepted it; the id may be unparseable (an album's array) — it still flew. */
    data class Sent(val id: Long?) : Uploaded

    data object Failed : Uploaded
}

/** The lane's running receipt: stop after a failure, did anything fly, the last id. */
private data class Flight(val stopped: Boolean, val any: Boolean, val last: Long?)

/**
 * THE CARBON LANE (the owner, 3/12: «every possible message in the main bot
 * that is not the firehose I want to be png carbon images» [translated]): a
 * born-once main-lane message is PAINTED — [CarbonText] shapes the card, the
 * edge presses it ([PngPress], silicon in the owner's teal) and uploads the
 * pages. Image-only: no caption, no text twin (the owner's 3/12 call), the
 * buttons ride the LAST page.
 *
 * The existing image laws hold, unchanged: no up-front wrap; a paged body
 * flies as ONE album; Telegram stores a photo at most 2560 px on its long
 * side, so paging is what keeps the zoom sharp; an album carries no
 * keyboard, so a message WITH buttons sends its last page as its own photo
 * (the feedback row stays at the bottom of the digest).
 *
 * A null answer means NOTHING flew — the caller speaks the text instead.
 * A non-null answer means at least one page flew (a later page may have
 * failed: the words are in the image that did land, never duplicated).
 */
// The lane's whole surface: two presses, the page plan, the album/keyboard
// law and the upload ladder — one home.
@Suppress("TooManyFunctions")
class CarbonLane(
    /** The silicon press — the fallback when the designed press is not on disk. */
    private val press: PngPress,
    /** THE DESIGNED PRESS (Chrome + Shiki) — first choice; null = silicon only. */
    private val html: HtmlPress? = null,
    /** The photo edge — production binds it to `TgApi.upload("sendPhoto", …)`. */
    private val upload: suspend (fields: Map<String, String>, file: File) -> JsonElement?,
    /** The album edge — production binds it to `TgApi.uploadAlbum("sendMediaGroup", …)`. */
    private val uploadAlbum: suspend (fields: Map<String, String>, files: List<File>) -> JsonElement? =
        { _, _ -> null },
    private val chatId: () -> String,
) {

    /** At most two Chrome renders at once: sharp pages without a render farm. */
    private val renderGate = Semaphore(HTML_CONCURRENCY)

    /** Which press the cards will ride — the boot line's honest word. */
    fun designed(): Boolean = html?.available() == true

    /** Sends [card] as one image (or one album, or the buttoned last page). Null = nothing flew. */
    suspend fun send(card: CarbonCard, loud: Boolean, markup: JsonObject?): Long? {
        // an empty document is not a card (the 2/12 empty-body law)
        val empty = card.doc.title == null && card.doc.blocks.isEmpty()
        // THE DESIGNED CARD FIRST (3/12): Chrome + Shiki; a missing stack or
        // a failed page falls back to the silicon press over the same doc.
        val pages = if (empty) null else htmlPages(card) ?: plainPages(card)
        return pages?.let { fly(it, loud, markup) }
    }

    /** The pages exist — upload them (the plan's law) and clean them on every exit. */
    private suspend fun fly(pages: List<File>, loud: Boolean, markup: JsonObject?): Long? = try {
        val flight = plan(pages, loud, markup)
        if (flight.any) flight.last ?: NO_ID else null
    } finally {
        pages.forEach { it.delete() }
    }

    /**
     * The designed pages: one HTML card per page, rendered **in parallel**
     * (two Chromes at most — a phone card never needs a render farm), each
     * on the IO dispatcher: the 2-second press never blocks the daemon's
     * coroutines. A failed page discards the batch (the silicon fallback
     * re-renders the whole document, so no half-album is ever uploaded).
     */
    private suspend fun htmlPages(card: CarbonCard): List<File>? {
        val press = html ?: return null
        val docs = CarbonPages.of(card.doc)
        val results = coroutineScope {
            docs.map { doc ->
                async(Dispatchers.IO) { renderGate.withPermit { press.press(CARBON, doc) } }
            }.awaitAll()
        }
        val ready = results.filterIsInstance<PressResult.Ready>().flatMap { it.pages }
        if (results.any { it !is PressResult.Ready }) press.clean(ready)
        return if (results.all { it is PressResult.Ready }) ready.takeIf { it.isNotEmpty() } else null
    }

    /** The silicon fallback: the same document as the plain monospace card. */
    private suspend fun plainPages(card: CarbonCard): List<File>? {
        val shot = PngRender.Shot(
            text = CarbonText.plain(card.doc),
            language = card.language ?: CarbonText.languageOf(card.doc),
        )
        // capLines = false: a born image has no text above to hold the rest
        val result = withContext(Dispatchers.IO) { press.press(CARBON, shot, capLines = false) }
        return (result as? PressResult.Ready)?.pages
    }

    /**
     * The send plan — the one place the album/keyboard law lives: no
     * buttons lets a paged body ride albums of ten; buttons demand the last
     * page as a single photo (an album cannot carry a reply_markup), with
     * the rest as albums.
     */
    private suspend fun plan(pages: List<File>, loud: Boolean, markup: JsonObject?): Flight = when {
        pages.size == 1 ->
            step(EMPTY) { photo(pages.single(), loud, markup) }

        markup == null ->
            pages.chunked(ALBUM_MAX).fold(EMPTY) { acc, chunk -> chunkStep(acc, chunk, loud) }

        pages.size == 2 ->
            step(step(EMPTY) { photo(pages.first(), loud, null) }) { photo(pages.last(), loud, markup) }

        else -> {
            val albums = pages.dropLast(1).chunked(ALBUM_MAX)
                .fold(EMPTY) { acc, chunk -> chunkStep(acc, chunk, loud) }
            step(albums) { photo(pages.last(), loud, markup) }
        }
    }

    /** One chunk: a lone page is a photo (an album needs two), the rest an album. */
    private suspend fun chunkStep(acc: Flight, chunk: List<File>, loud: Boolean): Flight = step(acc) {
        if (chunk.size == 1) photo(chunk.single(), loud, null) else album(chunk, loud)
    }

    /** The ladder: a stopped flight never tries again; a failure stops it; a send records its id. */
    private suspend fun step(acc: Flight, attempt: suspend () -> Uploaded): Flight = when {
        acc.stopped -> acc
        else -> when (val uploaded = attempt()) {
            is Uploaded.Sent -> Flight(stopped = false, any = true, last = uploaded.id ?: acc.last)
            Uploaded.Failed -> Flight(stopped = true, any = acc.any, last = acc.last)
        }
    }

    @Suppress("TooGenericExceptionCaught") // the lane never raises; one exit per honest failure
    private suspend fun photo(file: File, loud: Boolean, markup: JsonObject?): Uploaded = try {
        Uploaded.Sent(idOf(upload(fields(loud, markup), file)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "carbon: photo upload failed (${e::class.simpleName})" }
        Uploaded.Failed
    }

    @Suppress("TooGenericExceptionCaught") // the lane never raises; one exit per honest failure
    private suspend fun album(files: List<File>, loud: Boolean): Uploaded = try {
        Uploaded.Sent(idOf(uploadAlbum(fields(loud, null), files)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "carbon: album upload failed (${e::class.simpleName})" }
        Uploaded.Failed
    }

    /** The wire fields the image doors share: the chat, the loudness, the buttons. */
    private fun fields(loud: Boolean, markup: JsonObject?): Map<String, String> = buildMap {
        put("chat_id", chatId())
        put("disable_notification", (!loud).toString())
        if (markup != null) put("reply_markup", PyText.jsonDumps(markup))
    }

    /** The born message's id; an album answers an array, so its first message is the anchor. */
    private fun idOf(response: JsonElement?): Long? = messageIdOf(response) ?: firstOfAlbum(response)

    private fun firstOfAlbum(response: JsonElement?): Long? {
        val first = ((response as? JsonObject)?.get("result") as? JsonArray)?.firstOrNull() as? JsonObject
        val id = first?.get("message_id") as? JsonPrimitive
        return id?.takeUnless { it.isString || it.content == "true" || it.content == "false" }
            ?.content
            ?.toLongOrNull()
    }

    private companion object {
        /** The press's own id prefix — the temp names read `png-carbon-…`. */
        const val CARBON = "carbon"

        /** sendMediaGroup's ceiling: boards of ten. */
        const val ALBUM_MAX = 10

        /** Concurrent Chrome renders (a paged body's two pages fly together). */
        const val HTML_CONCURRENCY = 2

        /** A flight with nothing behind it. */
        val EMPTY = Flight(stopped = false, any = false, last = null)

        /** The sentinel id for a send the wire accepted but answered no id for. */
        const val NO_ID = 0L
    }
}

/**
 * THE MAIN LANE, PAINTED: the born-once notices that ride the commands leg —
 * zconn's incidents, the notifications' key moments — become carbon cards,
 * and a failed render falls back to the SAME decision as text (the words
 * always arrive). Live-edited cards never ride this leg: question boards,
 * deploy targets and menu mirrors keep their text shape on purpose
 * (Telegram cannot re-paint a photo in place).
 */
class CarbonLeg(
    private val inner: SendLeg,
    private val lane: CarbonLane,
) : SendLeg {

    override suspend fun deliver(decision: ShadowDecision, loud: Boolean) {
        val card = CarbonText.message(decision.text)?.let(::cardOf)
        if (card == null || lane.send(card, loud, null) == null) inner.deliver(decision, loud)
    }

    override suspend fun deliverMarkup(
        decision: ShadowDecision,
        loud: Boolean,
        markup: JsonObject?,
        rich: Boolean,
    ): Long? {
        val id = CarbonText.message(decision.text)?.let(::cardOf)?.let { lane.send(it, loud, markup) }
        return id ?: inner.deliverMarkup(decision, loud, markup, rich)
    }

    private fun cardOf(doc: CarbonDoc): CarbonCard = CarbonCard(doc, CarbonText.languageOf(doc))
}
