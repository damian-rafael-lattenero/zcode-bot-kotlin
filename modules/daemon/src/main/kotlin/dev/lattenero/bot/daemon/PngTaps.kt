package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.CarbonPages
import dev.lattenero.bot.channel.CardBlock
import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.PngShots
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import java.io.File

private val logger = KotlinLogging.logger {}

/**
 * THE 📸 TAP'S EDGE — the registry holds the text, this turns it into an
 * image and hands the bytes to Telegram.
 *
 * The meaning: `shoot(id)` is a small transaction — look up the shot, press
 * it ([PngPress]: silicon's resolution ladder, paging, the wrap last
 * resort; the UNIFIED diff rides the designed press — [HtmlPress] — and
 * falls back to the mono card), upload the PNGs, delete them. A successful
 * send answers null (the image IS the feedback); every miss answers the
 * honest words the tap speaks as a toast.
 */
class PngTaps(
    private val shots: PngShots,
    /** The upload edge — production binds it to `TgApi.upload("sendPhoto", …)`. */
    private val upload: suspend (fields: Map<String, String>, file: File) -> Unit,
    /** The album edge — production binds it to `TgApi.uploadAlbum("sendMediaGroup", …)`. */
    private val uploadAlbum: suspend (fields: Map<String, String>, files: List<File>) -> Unit =
        { _, _ -> },
    /** The exec edge — production binds it to silicon via ProcessBuilder. */
    exec: (argv: List<String>) -> Int = { argv ->
        ProcessBuilder(argv).redirectErrorStream(true).start().waitFor()
    },
    private val chatId: () -> String,
    tmpDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * THE DESIGNED PRESS (the owner, 4/12): a diff's UNIFIED view is a card
     * ([CarbonHtml]) painted by Chrome — `+`/`−` rows colored, the file in
     * the subtitle. Null = the mono fallback (silicon).
     */
    private val html: HtmlPress? = null,
) {

    private val press = PngPress(exec, tmpDir, clock)

    /**
     * Renders and sends the shot behind [id]. Null = the photo flew; a
     * string = what the tap says out loud (a stale id, a failed render, a
     * rejected upload).
     */
    @Suppress("ReturnCount") // one exit per shot kind: unified, its fallback, the plain press
    suspend fun shoot(id: Int): String? {
        val shot = shots.get(id) ?: return PngShots.MISS
        if (shot.language == PngRender.UNIFIED) {
            val designed = unifiedPages(id, shot)
            if (designed != null) return uploadAndClean(id, designed)
            // the designed press is missing/failed: the mono card, still whole
            return when (val pressed = press.press("tap-$id", shot.copy(language = null))) {
                is PressResult.Ready -> uploadAndClean(id, pressed.pages)
                PressResult.NoImage, PressResult.WrappedNoImage -> RENDER_FAILED
                PressResult.TooBig -> TOO_BIG
            }
        }
        return when (val pressed = press.press("tap-$id", shot)) {
            is PressResult.Ready -> uploadAndClean(id, pressed.pages)
            PressResult.NoImage -> RENDER_FAILED
            PressResult.TooBig -> TOO_BIG
            PressResult.WrappedNoImage -> RENDER_FAILED
        }
    }

    /**
     * THE UNIFIED CARD: the diff text as one designed doc — the file path as
     * the subtitle, the `+`/`−` rows painted by [CarbonHtml]. Pages split at
     * the photo ceiling; a failed page discards the batch (nothing half-flies).
     */
    private fun unifiedPages(id: Int, shot: PngRender.Shot): List<File>? {
        val press = html ?: return null
        val doc = CarbonDoc(
            title = "Unified diff",
            subtitle = shot.title,
            badge = "DIFF",
            blocks = listOf(CardBlock.Code(shot.text, PngRender.DIFF)),
        )
        val batch = CarbonPages.of(doc).fold(Batch(ok = true, files = emptyList())) { acc, page ->
            if (!acc.ok) {
                acc
            } else {
                when (val result = press.press("tap-$id", page)) {
                    is PressResult.Ready -> Batch(ok = true, files = acc.files + result.pages)
                    else -> {
                        press.clean(acc.files)
                        Batch(ok = false, files = emptyList())
                    }
                }
            }
        }
        return batch.files.takeIf { batch.ok && it.isNotEmpty() }
    }

    /** The unified batch's running receipt: still good, and the pages it produced. */
    private data class Batch(val ok: Boolean, val files: List<File>)

    /** The upload leg, with the temp pages dying on every exit. */
    @Suppress("TooGenericExceptionCaught") // one exit per honest miss
    private suspend fun uploadAndClean(id: Int, pages: List<File>): String? = try {
        send(id, pages)
        null
    } catch (e: CancellationException) {
        throw e // structured concurrency: a shutdown is never an upload failure
    } catch (e: Exception) {
        logger.warn(e) { "png shot $id: upload failed" }
        UPLOAD_FAILED.format(e.message ?: e::class.simpleName.orEmpty())
    } finally {
        press.clean(pages)
    }

    /** One image = the plain photo door; many = one album, all reply-anchored. */
    private suspend fun send(id: Int, files: List<File>) {
        if (files.size == 1) upload(fieldsOf(id), files.single()) else uploadAlbum(fieldsOf(id), files)
    }

    /**
     * The send's plain fields — plus the ANCHOR when the button's message is
     * known: the photo replies TO THAT MESSAGE, so Telegram quotes the box's
     * title/command right above the image and the picture never drowns at
     * the bottom of the thread. `allow_sending_without_reply` keeps the
     * upload alive if the owner deleted the box meanwhile.
     */
    private fun fieldsOf(id: Int): Map<String, String> = buildMap {
        put("chat_id", chatId())
        put("disable_notification", "true")
        shots.anchor(id)?.let {
            put("reply_parameters", """{"message_id":$it,"allow_sending_without_reply":true}""")
        }
    }

    private companion object {
        const val RENDER_FAILED =
            "🖼️ Could not draw that block (silicon failed) — the text above is still the truth."
        const val TOO_BIG =
            "🖼️ That block does not fit as a photo (too tall or too wide for Telegram) — the text above is the truth."
        const val UPLOAD_FAILED = "📡 The PNG did not fly: %s — try again in a moment."
    }
}
