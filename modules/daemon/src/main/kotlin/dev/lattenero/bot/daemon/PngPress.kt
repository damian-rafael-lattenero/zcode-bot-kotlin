package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.atomic.AtomicLong

private val logger = KotlinLogging.logger {}

/**
 * What one press answered: the page FILES that flew from silicon (the
 * caller uploads and then deletes them), or the honest reason no image
 * exists. The reasons are typed so every caller maps them to its own words
 * — the tap's toast, the carbon lane's silent fallback to text.
 */
sealed interface PressResult {
    /** The pages exist, in order; a paged body keeps counting its gutter. */
    data class Ready(val pages: List<File>) : PressResult

    /** Silicon exited without writing a file (the measured 25/11 silent zero). */
    data object NoImage : PressResult

    /** Every scale drew, but no render fits Telegram's photo ceilings. */
    data object TooBig : PressResult

    /** The last-resort wrapped retry wrote no image. */
    data object WrappedNoImage : PressResult
}

/**
 * THE PRESS — one body (a [PngRender.Shot]) to page files, the render half
 * shared by the 📸 tap ([PngTaps]) and the born-as-image main lane
 * ([CarbonLane]). The laws are PngTaps' own, moved not changed: whole lines
 * with no up-front wrapping, the resolution ladder down to 1×, the wrap
 * pass only when the ceiling refuses every scale, pages split at
 * [PngRender.PAGE_LINES], and `diff` rides the JVM drawer ([DiffPng]).
 *
 * Edge, not core: the only effects are the temp files and the injected exec
 * (production: silicon by absolute path — launchd's PATH is narrow).
 */
class PngPress(
    private val exec: (argv: List<String>) -> Int = { argv ->
        ProcessBuilder(argv).redirectErrorStream(true).start().waitFor()
    },
    private val tmpDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val seq = AtomicLong()

    /**
     * Renders [shot] as one or more pages. The caller owns the returned
     * files (upload, then [clean]); every failure path cleans its own
     * partial output — no temp survives a failed press.
     *
     * [capLines] is the TAP's law (a shot rides beside a whole text message:
     * past [PngRender.MAX_LINES] the image says what stayed behind «in the
     * text above»). A BORN image has no text above — [CarbonLane] turns it
     * off and the body pages WHOLE, however many pages it takes.
     */
    @Suppress("TooGenericExceptionCaught", "ReturnCount") // one exit per honest failure; a crash is NoImage
    fun press(id: String, shot: PngRender.Shot, capLines: Boolean = true): PressResult {
        // WHOLE LINES + THE PAGES (measured 25/11): a long body is SPLIT into
        // as many SHARP images as it needs — one tall photo would be
        // downscaled to mush. A diff is never paged: the drawer caps its rows.
        val pages = if (shot.language == DIFF_LANGUAGE) {
            listOf(shot.text)
        } else {
            PngRender.pages(if (capLines) PngRender.fit(shot.text) else shot.text)
        }
        val token = "$id-${clock()}-${seq.incrementAndGet()}"
        val sources = pages.indices.map { File(tmpDir, "png-$token-$it.txt") }
        val outputs = pages.indices.map { File(tmpDir, "png-$token-$it.png") }
        return try {
            val files = mutableListOf<File>()
            for ((index, page) in pages.withIndex()) {
                sources[index].writeText(page)
                when (imageOf(shot, page, sources[index], outputs[index], index)) {
                    Drawn.IMAGE -> files += turned(outputs[index])
                    // THE SILENT ZERO (measured 25/11): silicon exits 0 and
                    // writes NOTHING when it cannot read its input — the exit
                    // code alone is not a receipt, so the FILE is the verdict
                    Drawn.NONE -> {
                        logger.warn {
                            "png $id: no image (file=${outputs[index].exists()} " +
                                "source=${sources[index].exists()} bytes=${sources[index].length()})"
                        }
                        return failed(PressResult.NoImage, outputs)
                    }
                    // the photo cannot exist at this width: the text wraps and
                    // silicon draws once more — a wrapped line beats a lost image
                    Drawn.TOO_BIG -> {
                        if (!wrapped(shot, page, sources[index], outputs[index], index)) {
                            logger.warn { "png $id: the wrapped retry wrote no image" }
                            return failed(PressResult.WrappedNoImage, outputs)
                        }
                        if (!PngRender.fitsPhoto(outputs[index].readBytes())) {
                            return failed(PressResult.TooBig, outputs)
                        }
                        files += turned(outputs[index])
                    }
                }
            }
            PressResult.Ready(files)
        } catch (e: CancellationException) {
            throw e // a shutdown is never a render failure
        } catch (e: Exception) {
            logger.warn(e) { "png $id: the press crashed (${e::class.simpleName})" }
            failed(PressResult.NoImage, outputs)
        } finally {
            sources.forEach { it.delete() }
        }
    }

    /** The pages are spent — the caller's upload finished or gave up. */
    fun clean(files: List<File>) {
        files.forEach { it.delete() }
    }

    /**
     * THE SIDEWAYS TURN (the owner, 7/12): a banner flies rotated onto the
     * phone's long axis — same pixels, ~2.2× bigger type. In place, and only
     * when the turn leaves a legal photo; the file always comes back.
     */
    private fun turned(file: File): File {
        PngTurn.turnIfWide(file)
        return file
    }

    /** A failure path: drop every partial output before answering. */
    private fun failed(result: PressResult, outputs: List<File>): PressResult {
        outputs.forEach { it.delete() }
        return result
    }

    /** What the image attempt answered: a legal photo, a photo too big, or nothing. */
    private enum class Drawn { IMAGE, TOO_BIG, NONE }

    /** The ladder's running verdict: did any scale draw, did one fit? */
    private data class Ladder(val drew: Boolean, val legal: Boolean)

    /**
     * THE IMAGE of one [page] — a sum with TWO constructors, dispatched on the
     * shot's language: a diff rides the side-by-side drawer, everything else
     * rides silicon's resolution ladder.
     */
    private fun imageOf(shot: PngRender.Shot, page: String, source: File, output: File, pageAt: Int): Drawn =
        when (shot.language) {
            DIFF_LANGUAGE -> if (DiffPng.render(shot.text, output, shot.title)) Drawn.IMAGE else Drawn.NONE
            else -> siliconImage(shot, page, source, output, pageAt)
        }

    /**
     * silicon at the LARGEST scale Telegram still accepts (3x when it fits, 2x
     * next, 1x last). A scale that drew but broke the ceilings answers
     * [Drawn.TOO_BIG] — the image exists, the photo does not.
     */
    private fun siliconImage(shot: PngRender.Shot, page: String, source: File, output: File, pageAt: Int): Drawn {
        val compact = page.count { it == '\n' } + 1 > PngRender.COMPACT_AFTER
        val verdict = (PngRender.MAX_SCALE downTo 1).fold(Ladder(drew = false, legal = false)) { acc, scale ->
            when {
                acc.legal -> acc
                else -> {
                    val drew = draw(shot, source, output, compact, scale, pageAt) == 0 && output.exists()
                    val legal = drew && PngRender.fitsPhoto(output.readBytes())
                    Ladder(drew = acc.drew || drew, legal = legal)
                }
            }
        }
        return when {
            verdict.legal -> Drawn.IMAGE
            verdict.drew -> Drawn.TOO_BIG
            else -> Drawn.NONE
        }
    }

    /**
     * ONE render at [scale]; silicon's exit code, with the last-resort retry
     * on the plain grammar when the slug is one silicon does not know (a bad
     * language must never cost the image).
     */
    @Suppress("LongParameterList") // the render's address: source, output, density, scale, page
    private fun draw(
        shot: PngRender.Shot,
        source: File,
        output: File,
        compact: Boolean,
        scale: Int,
        pageAt: Int,
    ): Int {
        output.delete() // a stale file from the previous scale is not a receipt
        val src = source.absolutePath
        val out = output.absolutePath
        val offset = offsetOf(pageAt)
        val code = exec(PngRender.arguments(shot, src, out, compact, scale, offset))
        if (code == 0 && output.exists()) return 0
        val plain = shot.copy(language = null)
        return exec(PngRender.arguments(plain, src, out, compact, scale, offset))
    }

    /**
     * THE LAST RESORT (the owner, 25/11): the whole-line render came out past
     * the photo ceilings, so [page] wraps where the image cannot exist and
     * silicon draws again. True = a file landed.
     */
    private fun wrapped(shot: PngRender.Shot, page: String, source: File, output: File, pageAt: Int): Boolean {
        source.writeText(PngRender.fit(PngRender.wrap(page)))
        val code = exec(PngRender.arguments(shot, source.absolutePath, output.absolutePath, false, 1, offsetOf(pageAt)))
        return code == 0 && output.exists()
    }

    /** THE CONTINUING GUTTER: page N opens at N × PAGE_LINES + 1, never at 1. */
    private fun offsetOf(pageAt: Int): Int = pageAt * PngRender.PAGE_LINES + 1

    private companion object {
        /** The diff's own slug — the side-by-side drawer owns it, never silicon. */
        const val DIFF_LANGUAGE = PngRender.DIFF
    }
}
