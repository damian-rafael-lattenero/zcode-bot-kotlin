package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.CarbonHtml
import dev.lattenero.bot.channel.PngRender
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/**
 * THE DESIGNED PRESS — one [CarbonDoc] to one PNG, the beautiful path:
 * [CarbonHtml] writes the card, `render.mjs` highlights its code with Shiki
 * and screenshots it in headless Chrome through CDP (exact crop, 2×
 * device pixels). No browser window, no network, no scripts in the HTML.
 *
 * The resolution ladder is the silicon press's law, in CSS pixels: 2× when
 * Telegram still stores the photo sharp, then 1.5×, then 1× — a page that
 * only fits at 1× is still the page. A broken stack (missing node, Chrome,
 * Shiki) answers [PressResult.NoImage] and the lane falls back to silicon.
 */
class HtmlPress(
    private val node: String,
    /** `render.mjs` — the installed tool ([TOOL_DIR] under the daemon's home). */
    private val script: File,
    private val chrome: String,
    private val tmpDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val exec: (argv: List<String>) -> Int = ::runWithTimeout,
) {

    /** Is the whole stack on disk? False = the lane never tries the HTML press. */
    fun available(): Boolean =
        File(node).canExecute() && File(chrome).canExecute() && script.isFile

    /**
     * One card, one page, one image: render at the largest scale that keeps
     * the PNG a legal Telegram photo. The caller owns the file.
     */
    @Suppress("TooGenericExceptionCaught", "ReturnCount") // one exit per honest failure; a crash is NoImage
    fun press(id: String, doc: CarbonDoc): PressResult {
        val stamp = clock()
        val html = File(tmpDir, "card-$id-$stamp.html")
        val png = File(tmpDir, "card-$id-$stamp.png")
        return try {
            html.writeText(CarbonHtml.of(doc))
            val verdict = SCALES.fold<Double, PressResult?>(null) { acc, scale ->
                if (acc != null) {
                    acc
                } else {
                    png.delete() // a stale file from the previous scale is not a receipt
                    val code = exec(
                        listOf(
                            node, script.absolutePath, chrome,
                            html.absolutePath, png.absolutePath, scale.toString(),
                        ),
                    )
                    when {
                        code != 0 || !png.exists() -> PressResult.NoImage
                        PngRender.fitsPhoto(png.readBytes()) -> PressResult.Ready(listOf(png))
                        else -> null // drew, but the photo ceilings refuse: step down
                    }
                }
            }
            val result = verdict ?: PressResult.TooBig.also { png.delete() }
            // THE SIDEWAYS TURN (the owner, 7/12): a wide card flies on the
            // phone's long axis; the photo ceiling is rotation-invariant.
            if (result is PressResult.Ready) result.pages.forEach { PngTurn.turnIfWide(it) }
            result
        } catch (e: CancellationException) {
            throw e // a shutdown is never a render failure
        } catch (e: Exception) {
            logger.warn(e) { "card $id: the html press crashed (${e::class.simpleName})" }
            PressResult.NoImage
        } finally {
            html.delete()
        }
    }

    /** The pages are spent — the caller's upload finished or gave up. */
    fun clean(files: List<File>) {
        files.forEach { it.delete() }
    }

    companion object {
        /** The stack's absolute paths: launchd's PATH is narrow (the silicon law). */
        const val NODE: String = "/opt/homebrew/bin/node"
        const val CHROME: String = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"

        /** The tools live under the daemon's own home: `<home>/tools/carbon/`. */
        const val TOOL_DIR: String = "tools/carbon"
        const val SCRIPT: String = "render.mjs"

        /** The resolution ladder: 2× first, then the largest that still fits. */
        private val SCALES = listOf(2.0, 1.5, 1.0)
    }
}

/** Chrome + Shiki + the shot: past this the press is a dead tap. */
private const val RENDER_TIMEOUT_SEC = 25L
private const val GRACE_SEC = 2L
private const val TIMEOUT_EXIT = 124

/** The exec edge: a bounded wait, then the process dies (no orphan Chrome). */
private fun runWithTimeout(argv: List<String>): Int {
    val process = ProcessBuilder(argv).redirectErrorStream(true).start()
    if (process.waitFor(RENDER_TIMEOUT_SEC, TimeUnit.SECONDS)) return process.exitValue()
    process.destroy()
    if (!process.waitFor(GRACE_SEC, TimeUnit.SECONDS)) process.destroyForcibly()
    return TIMEOUT_EXIT
}
