package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.CardBlock
import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.PngRender
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * HtmlPress — the designed press' transaction: the HTML reaches the
 * renderer, the PNG comes back, the scale steps down only when the photo
 * ceilings refuse, and no temp survives either way.
 */
class HtmlPressTest {

    private val dir: File = Files.createTempDirectory("html-press-test").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun doc(): CarbonDoc = CarbonDoc(
        title = "Digest",
        symbol = "◆",
        subtitle = "a turn",
        blocks = listOf(CardBlock.Code("fun main() = 1", "kotlin")),
    )

    private fun pngOf(width: Int, height: Int): ByteArray = ByteArray(24).also { bytes ->
        bytes[0] = 0x89.toByte()
        bytes[1] = 'P'.code.toByte()
        listOf(16 to width, 20 to height).forEach { (at, value) ->
            bytes[at] = (value shr 24).toByte()
            bytes[at + 1] = (value shr 16).toByte()
            bytes[at + 2] = (value shr 8).toByte()
            bytes[at + 3] = value.toByte()
        }
    }

    private fun press(exec: (List<String>) -> Int): HtmlPress = HtmlPress(
        node = "/bin/ls",
        script = File(dir, "render.mjs"),
        chrome = "/bin/ls",
        tmpDir = dir,
        clock = { 1L },
        exec = exec,
    )

    @Test
    fun `the html reaches the renderer and the png comes back`(): Unit {
        val seen = mutableListOf<String>()
        val press = press { argv ->
            seen += File(argv[3]).readText()
            File(argv[4]).writeBytes(pngOf(1200, 900))
            0
        }
        val result = press.press("card", doc())
        assertTrue(result is PressResult.Ready, "$result")
        val file = (result as PressResult.Ready).pages.single()
        assertTrue(file.exists())
        assertTrue("◆" in seen.single() && "Digest" in seen.single(), "the card reached Chrome")
        assertTrue("carbon-src" in seen.single(), "the code rides the Shiki placeholder")
        assertEquals(listOf(file), dir.listFiles().orEmpty().toList(), "the html temp died, the png stays for the upload")
        press.clean(listOf(file))
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `the scale steps down until the photo is legal`(): Unit {
        val scales = mutableListOf<String>()
        var call = 0 // the fixture's counter
        val press = press { argv ->
            scales += argv[5]
            call += 1
            File(argv[4]).writeBytes(if (call == 1) pngOf(9000, 200) else pngOf(1200, 900))
            0
        }
        val result = press.press("card", doc())
        assertTrue(result is PressResult.Ready, "$result")
        assertEquals(listOf("2.0", "1.5"), scales)
    }

    @Test
    fun `a wide card turns onto the phone's long axis`() {
        // the owner, 7/12: the same turn as every other image door
        val press = press { argv ->
            File(argv[4]).writeBytes(realPng(900, 300))
            0
        }
        val result = press.press("card", doc())
        assertTrue(result is PressResult.Ready, "$result")
        val file = (result as PressResult.Ready).pages.single()
        val dims = requireNotNull(PngRender.dimensions(file.readBytes())) { "the card carries an IHDR" }
        assertEquals(300, dims.first, "the banner's width becomes its height")
        assertEquals(900, dims.second, "the line now runs along the phone's long axis")
        press.clean(listOf(file))
    }

    /** A real PNG: the orientation edge decodes pixels, a header-only fake is not enough. */
    private fun realPng(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().also { out ->
            ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()

    @Test
    fun `a renderer that refuses answers no image and leaves no temp`(): Unit {
        val press = press { 1 }
        assertEquals(PressResult.NoImage, press.press("card", doc()))
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "no html, no png")
    }

    @Test
    fun `a page too big at every scale is too big, not a broken card`(): Unit {
        val press = press { argv ->
            File(argv[4]).writeBytes(pngOf(200, 5000))
            0
        }
        assertEquals(PressResult.TooBig, press.press("card", doc()))
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the doomed png dies")
    }

    @Test
    fun `availability is the stack on disk`(): Unit {
        val missing = press { 0 }
        assertFalse(missing.available(), "no render.mjs, no designed press")
        File(dir, "render.mjs").writeText("// probe")
        assertTrue(missing.available(), "node, chrome and the script exist")
    }
}
