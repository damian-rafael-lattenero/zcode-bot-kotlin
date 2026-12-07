package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import io.github.oshai.kotlinlogging.KotlinLogging
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO

private val logger = KotlinLogging.logger {}

/**
 * THE SIDEWAYS TURN — one finished PNG, rotated 90° clockwise when it is a
 * banner (the owner, 7/12: some shots are «too wide, one line super wide»).
 *
 * The phone is ~1:2.2 tall: an upright wide image is fitted to its SHORT
 * side, the turned one to its LONG side, so the same pixels read ~2.2× bigger
 * at the price of turning the phone. The renderers never learn to draw
 * sideways: every image door ends its file here — silicon ([PngPress]), the
 * AWT diff (also [PngPress]) and the Chrome card ([HtmlPress]).
 *
 * A quarter turn is pixel-exact, and the turn only replaces the file when
 * the result is still a legal Telegram photo: a failed turn leaves the shot
 * upright, never a lost image.
 */
object PngTurn {

    /**
     * Turns [file] in place when its own IHDR says it is a banner; true = the
     * file now lies on the phone's long axis. A header without pixels (the
     * tests' fixture) is not a receipt: false, untouched.
     */
    @Suppress("ReturnCount") // one exit per honest refusal; the file is the receipt
    fun turnIfWide(file: File): Boolean {
        val (width, height) = dimensionsOf(file) ?: return false
        if (PngRender.orientation(width, height) == PngRender.Orientation.UPRIGHT) return false
        val image = ImageIO.read(file) ?: return false
        val temp = File.createTempFile("turned-", ".png", file.absoluteFile.parentFile)
        return try {
            val wrote = ImageIO.write(turned(image), "png", temp)
            val legal = wrote && PngRender.fitsPhoto(temp.readBytes())
            if (legal) Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            legal
        } catch (e: IOException) {
            logger.warn(e) { "png turn: ${file.name} stays upright" }
            false
        } finally {
            temp.delete()
        }
    }

    /**
     * THE CLOCKWISE QUARTER TURN, pure: (x, y) → (height − 1 − y, x). The text
     * reads top-to-bottom; the owner turns the phone counter-clockwise (top
     * edge to the left). Four quarter turns restore every pixel.
     */
    fun turned(source: BufferedImage): BufferedImage {
        val width = source.width
        val height = source.height
        val pixels = source.getRGB(0, 0, width, height, null, 0, width)
        val rotated = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                rotated[x * height + (height - 1 - y)] = pixels[y * width + x]
            }
        }
        val target = BufferedImage(height, width, typeOf(source))
        target.setRGB(0, 0, height, width, rotated, 0, height)
        return target
    }

    /** The dimensions from the PNG's own 24-byte prefix — no full decode. */
    private fun dimensionsOf(file: File): Pair<Int, Int>? =
        file.inputStream().use { stream ->
            PngRender.dimensions(stream.readNBytes(PngRender.IHDR_END))
        }

    /** The turned canvas keeps alpha when the source has it. */
    private fun typeOf(source: BufferedImage): Int =
        if (source.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
}
