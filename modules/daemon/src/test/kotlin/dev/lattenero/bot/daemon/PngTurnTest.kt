package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PngTurn — the banner's quarter turn: clockwise, pixel-exact, four turns
 * home, applied only past 3:1 and only when the result is still a legal photo.
 */
class PngTurnTest {

    private val dir: File = Files.createTempDirectory("png-turn-test").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `a wide png turns clockwise in place`() {
        val file = writePng("wide.png", 9, 3)
        assertTrue(PngTurn.turnIfWide(file), "9:3 is a banner")
        val dims = requireNotNull(PngRender.dimensions(file.readBytes())) { "the turned file carries an IHDR" }
        assertEquals(3, dims.first, "the width becomes the height")
        assertEquals(9, dims.second, "the banner now lies on the long axis")
        val turned = ImageIO.read(file)
        for (y in 0 until 3) {
            for (x in 0 until 9) {
                assertEquals(pixel(x, y), turned.getRGB(2 - y, x), "($x,$y) lands at (${2 - y},$x)")
            }
        }
    }

    @Test
    fun `an upright shot stays byte-identical`() {
        val file = writePng("square.png", 30, 30)
        val before = file.readBytes()
        assertFalse(PngTurn.turnIfWide(file), "1:1 is not a banner")
        assertTrue(before.contentEquals(file.readBytes()), "no decode, no re-encode, no drift")
    }

    @Test
    fun `four quarter turns restore every pixel`() {
        val original = imageOf(7, 3)
        var turned = original
        repeat(4) { turned = PngTurn.turned(turned) }
        assertEquals(original.width, turned.width)
        assertEquals(original.height, turned.height)
        for (y in 0 until original.height) {
            for (x in 0 until original.width) {
                assertEquals(original.getRGB(x, y), turned.getRGB(x, y), "($x,$y) came home")
            }
        }
    }

    @Test
    fun `a header without pixels is left alone`() {
        val file = File(dir, "fake.png")
        file.writeBytes(headerOf(900, 300))
        assertFalse(PngTurn.turnIfWide(file), "a header is not an image")
        val dims = requireNotNull(PngRender.dimensions(file.readBytes())) { "the header still reads" }
        assertEquals(900, dims.first, "the file is untouched")
    }

    /** [width] × [height], every pixel carrying its own coordinates. */
    private fun imageOf(width: Int, height: Int): BufferedImage =
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { image ->
            for (y in 0 until height) {
                for (x in 0 until width) {
                    image.setRGB(x, y, pixel(x, y))
                }
            }
        }

    private fun pixel(x: Int, y: Int): Int = 0xFF000000.toInt() or (x shl 8) or y

    private fun writePng(name: String, width: Int, height: Int): File =
        File(dir, name).also { file ->
            assertTrue(ImageIO.write(imageOf(width, height), "png", file), "the fixture is a real PNG")
        }

    /** A PNG's 24-byte prefix, no pixels behind it. */
    private fun headerOf(width: Int, height: Int): ByteArray = ByteArray(PngRender.IHDR_END).also { bytes ->
        bytes[0] = 0x89.toByte()
        bytes[1] = 'P'.code.toByte()
        listOf(16 to width, 20 to height).forEach { (at, value) ->
            bytes[at] = (value shr 24).toByte()
            bytes[at + 1] = (value shr 16).toByte()
            bytes[at + 2] = (value shr 8).toByte()
            bytes[at + 3] = value.toByte()
        }
    }
}
