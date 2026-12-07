package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.PngShots
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The 📸 tap's transaction: unknown id = the honest miss (no render, no
 * upload), a render uploads once, an unknown slug retries WITHOUT the
 * language, and the temp files never survive the tap.
 */
class PngTapsTest {

    private val dir: File = Files.createTempDirectory("png-taps-test").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun taps(
        shots: PngShots,
        exit: List<Int> = listOf(0),
        uploaded: MutableList<File> = mutableListOf(),
        calls: MutableList<List<String>> = mutableListOf(),
        fields: MutableList<Map<String, String>> = mutableListOf(),
        uploadFails: Boolean = false,
        png: ByteArray = "png".toByteArray(),
        sources: MutableList<String> = mutableListOf(),
        writesFile: Boolean = true,
        bytes: MutableList<ByteArray> = mutableListOf(),
        pngSeq: List<ByteArray> = emptyList(),
        album: MutableList<List<File>> = mutableListOf(),
        html: HtmlPress? = null,
    ): PngTaps {
        var i = 0
        return PngTaps(
            shots = shots,
            uploadAlbum = { _, files -> album += files },
            upload = { sent, file ->
                if (uploadFails) throw IllegalStateException("boom")
                fields += sent
                uploaded += file
                bytes += file.readBytes() // the temp dies right after the tap
            },
            exec = { argv ->
                calls += argv
                sources += File(argv.last()).readText() // read BEFORE the temp dies
                val call = i
                val code = exit.getOrElse(i++) { exit.last() }
                if (code == 0 && writesFile) {
                    File(argv[argv.indexOf("--output") + 1]).writeBytes(pngSeq.getOrNull(call) ?: png)
                }
                code
            },
            chatId = { "555" },
            tmpDir = dir,
            clock = { 1_000L },
            html = html,
        )
    }

    /** A minimal PNG header: signature + IHDR length + type + width + height. */
    private fun pngOf(width: Int, height: Int): ByteArray = ByteArray(24).also { b ->
        b[0] = 0x89.toByte()
        b[1] = 'P'.code.toByte()
        listOf(16 to width, 20 to height).forEach { (at, value) ->
            b[at] = (value shr 24).toByte()
            b[at + 1] = (value shr 16).toByte()
            b[at + 2] = (value shr 8).toByte()
            b[at + 3] = value.toByte()
        }
    }

    @Test
    fun `a diff rides the drawer, never silicon`() {
        // the owner, 25/11: an edit's image IS the side-by-side view — the
        // drawer paints it in the JVM, so silicon never even runs
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("- 4 │ val old = 1\n+ 5 │ val new = 2", "diff"))
        val uploaded = mutableListOf<File>()
        val calls = mutableListOf<List<String>>()
        val bytes = mutableListOf<ByteArray>()
        val answer = runBlocking {
            taps(shots, uploaded = uploaded, calls = calls, bytes = bytes).shoot(id)
        }
        assertNull(answer, "the image IS the feedback")
        assertTrue(calls.isEmpty(), "the diff never reaches silicon")
        assertEquals(1, uploaded.size)
        assertEquals(0x89.toByte(), bytes.single()[0], "the upload starts with the PNG signature")
        assertTrue(PngRender.fitsPhoto(bytes.single()), "the canvas is a legal photo")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "both temp files die with the tap")
    }

    /** The designed press over a fake exec: it reads the card, writes the PNG. */
    private fun htmlPress(seen: MutableList<String>, works: Boolean = true): HtmlPress = HtmlPress(
        node = "/bin/ls",
        script = File(dir, "render.mjs"),
        chrome = "/bin/ls",
        tmpDir = dir,
        clock = { 1_000L },
        exec = { argv ->
            seen += File(argv[3]).readText()
            if (works) File(argv[4]).writeBytes(pngOf(1200, 900))
            if (works) 0 else 1
        },
    )

    @Test
    fun `a unified diff rides the designed card`() {
        // the owner, 4/12: the second door of a hunk — one card, colored
        // rows, the file named in the subtitle
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("− 4│ old\n+ 5│ new", PngRender.UNIFIED, "/tmp/a.kt"))
        val uploaded = mutableListOf<File>()
        val bytes = mutableListOf<ByteArray>()
        val seen = mutableListOf<String>()
        val answer = runBlocking {
            taps(shots, uploaded = uploaded, bytes = bytes, html = htmlPress(seen)).shoot(id)
        }
        assertNull(answer, "the image IS the feedback")
        assertEquals(1, uploaded.size)
        val card = seen.single()
        assertTrue("Unified diff" in card && "/tmp/a.kt" in card, "the card names what it shows:\n$card")
        assertTrue("dl add" in card && "dl del" in card, "the rows are painted, not plain:\n$card")
        assertEquals(0x89.toByte(), bytes.single()[0], "the upload is a PNG")
    }

    @Test
    fun `a broken designed press falls back to the mono card`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("− 4│ old\n+ 5│ new", PngRender.UNIFIED, "/tmp/a.kt"))
        val uploaded = mutableListOf<File>()
        val sources = mutableListOf<String>()
        val seen = mutableListOf<String>()
        val answer = runBlocking {
            taps(shots, uploaded = uploaded, sources = sources, html = htmlPress(seen, works = false)).shoot(id)
        }
        assertNull(answer, "the silicon fallback still flies")
        assertTrue(seen.isNotEmpty(), "the designed press was tried first")
        assertEquals(1, uploaded.size)
        assertTrue("− 4│ old" in sources.single(), "the fallback renders the same hunk:\n${sources.single()}")
    }

    @Test
    fun `a long body flies as one album of sharp pages`() {
        // measured 25/11: Telegram stores a photo at most 2560 px on its long
        // side, so 400 lines in one image would be downscaled to mush. The
        // body pages into 120-line images and they ride ONE album.
        val shots = PngShots()
        val id = shots.register(PngRender.Shot((1..400).joinToString("\n") { "line $it" }, "log"))
        val album = mutableListOf<List<File>>()
        val uploaded = mutableListOf<File>()
        val answer = runBlocking { taps(shots, uploaded = uploaded, album = album).shoot(id) }
        assertNull(answer, "the album flew")
        assertEquals(4, album.single().size, "400 lines = 4 pages of at most ${PngRender.PAGE_LINES}")
        assertTrue(uploaded.isEmpty(), "a paged body never rides sendPhoto")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "every page's temps die")
    }

    @Test
    fun `an unknown id is the miss and nothing runs`() {
        val uploaded = mutableListOf<File>()
        val calls = mutableListOf<List<String>>()
        val answer = runBlocking { taps(PngShots(), uploaded = uploaded, calls = calls).shoot(404) }
        assertEquals(PngShots.MISS, answer)
        assertTrue(calls.isEmpty(), "no render for a stale id")
        assertTrue(uploaded.isEmpty(), "no upload for a stale id")
    }

    @Test
    fun `a registered shot renders once and uploads once`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("ls | first 3", "nu"))
        val uploaded = mutableListOf<File>()
        val calls = mutableListOf<List<String>>()
        val answer = runBlocking { taps(shots, uploaded = uploaded, calls = calls).shoot(id) }
        assertNull(answer, "the image IS the feedback")
        assertEquals(1, calls.size)
        assertEquals("sh", calls.first()[calls.first().indexOf("--language") + 1], "nu rides the shell grammar")
        assertEquals(1, uploaded.size)
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the temp source and PNG die with the tap")
    }

    @Test
    fun `an unknown slug retries on the plain grammar and still flies`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("weird", "weird-dsl"))
        val uploaded = mutableListOf<File>()
        val calls = mutableListOf<List<String>>()
        val answer = runBlocking {
            taps(shots, exit = listOf(1, 0), uploaded = uploaded, calls = calls).shoot(id)
        }
        assertNull(answer)
        assertEquals(2, calls.size, "one refused render, one plain retry")
        // silicon cannot draw without a language (measured 25/11): the retry
        // rides the plain grammar instead of dropping the flag
        assertEquals(PngRender.PLAIN, calls.last()[calls.last().indexOf("--language") + 1])
        assertEquals(1, uploaded.size)
    }

    @Test
    fun `a render that never succeeds speaks instead of uploading`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("x", "kotlin"))
        val uploaded = mutableListOf<File>()
        val answer = runBlocking {
            taps(shots, exit = listOf(1, 1), uploaded = uploaded).shoot(id)
        }
        assertTrue(answer!!.contains("silicon"), "the miss names the renderer: $answer")
        assertTrue(uploaded.isEmpty(), "no half-baked upload")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the temp files die even on failure")
    }

    @Test
    fun `an upload failure speaks with its reason`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("x", "kotlin"))
        val answer = runBlocking { taps(shots, uploadFails = true).shoot(id) }
        assertTrue(answer!!.contains("boom"), "the reason rides the words: $answer")
    }

    @Test
    fun `an anchored shot replies to the button's own message`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("ls | first 3", "nu"))
        shots.attach(id, 73123)
        val fields = mutableListOf<Map<String, String>>()
        runBlocking { taps(shots, fields = fields).shoot(id) }
        val reply = fields.single()["reply_parameters"]
        assertTrue(reply != null && "73123" in reply, "the photo quotes the box above it: $reply")
        assertTrue("allow_sending_without_reply" in reply!!, "a deleted box never blocks the upload")
    }

    @Test
    fun `a shot with no anchor uploads bare`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("ls", "nu"))
        val fields = mutableListOf<Map<String, String>>()
        runBlocking { taps(shots, fields = fields).shoot(id) }
        assertTrue("reply_parameters" !in fields.single(), "no anchor, no quote: ${fields.single()}")
    }

    @Test
    fun `an image past the photo ceilings speaks instead of uploading`() {
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("x".repeat(5000), "kotlin"))
        val uploaded = mutableListOf<File>()
        val answer = runBlocking {
            taps(shots, uploaded = uploaded, png = pngOf(200, 5000)).shoot(id)
        }
        assertTrue(answer!!.contains("does not fit as a photo"), "the reason names the ceiling: $answer")
        assertTrue(uploaded.isEmpty(), "a doomed upload never flies")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the temp files die")
    }

    @Test
    fun `the ladder steps down until the photo is legal`() {
        // the owner, 25/11: 3x when it fits. Here 3x is a 45:1 banner Telegram
        // refuses, so 2x lands — one step down, same whole line.
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("y".repeat(250), "kotlin"))
        val calls = mutableListOf<List<String>>()
        val uploaded = mutableListOf<File>()
        val answer = runBlocking {
            taps(shots, calls = calls, uploaded = uploaded, pngSeq = listOf(pngOf(9000, 200), pngOf(1200, 400)))
                .shoot(id)
        }
        assertNull(answer, "the tap flew")
        assertEquals(2, calls.size, "the refused 3x handed over to 2x")
        assertEquals("Hack=52", calls.last()[calls.last().indexOf("--font") + 1], "2x doubles the face")
        assertEquals(1, uploaded.size)
    }

    @Test
    fun `a super-wide shot flies turned onto the phone's long axis`() {
        // the owner, 7/12: a one-line shot is «super wide»; the finished PNG
        // turns 90° so the line rides the screen's long side (~2.2× bigger)
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("x".repeat(300), "kotlin"))
        val bytes = mutableListOf<ByteArray>()
        val answer = runBlocking {
            taps(shots, bytes = bytes, png = realPng(900, 300)).shoot(id)
        }
        assertNull(answer, "the tap flew")
        val dims = requireNotNull(PngRender.dimensions(bytes.single())) { "the upload carries an IHDR" }
        assertEquals(300, dims.first, "the banner's width becomes its height")
        assertEquals(900, dims.second, "the line now runs along the phone's long axis")
    }

    /** A real PNG: the orientation edge decodes pixels, a header-only fake is not enough. */
    private fun realPng(width: Int, height: Int): ByteArray =
        ByteArrayOutputStream().also { out ->
            ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()

    @Test
    fun `a line no scale can hold wraps as the last resort`() {
        // three scales refused, then the wrap pass: the tap still flies and
        // wrapping never loses a character
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("y".repeat(250), "kotlin"))
        val sources = mutableListOf<String>()
        val calls = mutableListOf<List<String>>()
        val uploaded = mutableListOf<File>()
        val answer = runBlocking {
            taps(
                shots,
                sources = sources,
                calls = calls,
                uploaded = uploaded,
                pngSeq = listOf(pngOf(9000, 200), pngOf(9000, 200), pngOf(9000, 200), pngOf(1200, 400)),
            ).shoot(id)
        }
        assertNull(answer, "the tap flew")
        assertEquals(4, calls.size, "3x, 2x, 1x, then the wrapped pass")
        assertEquals(3, sources.last().split('\n').size, "the wrap pass cut at the width law")
        assertEquals(250, sources.last().replace("\n", "").length, "nothing was lost")
        assertEquals(1, uploaded.size)
    }

    @Test
    fun `the source silicon sees is whole - no wrapping up front`() {
        // the owner, 25/11: no image is wrapped. The render grows as wide as
        // its longest line; the text above keeps the same line, copyable.
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("y".repeat(250), "kotlin"))
        val sources = mutableListOf<String>()
        runBlocking { taps(shots, sources = sources).shoot(id) }
        assertEquals(1, sources.single().split('\n').size, "one whole line: ${sources.single().length}")
        assertEquals(250, sources.single().trim().length, "every character reached the renderer")
    }

    @Test
    fun `a render past the photo ceilings wraps and renders again`() {
        // the last resort only: every scale is refused, so the retry wraps at
        // the width law and the tap still flies
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("y".repeat(250), "kotlin"))
        val sources = mutableListOf<String>()
        val calls = mutableListOf<List<String>>()
        val uploaded = mutableListOf<File>()
        val answer = runBlocking {
            taps(
                shots,
                uploaded = uploaded,
                calls = calls,
                sources = sources,
                pngSeq = listOf(pngOf(9000, 200), pngOf(9000, 200), pngOf(9000, 200), pngOf(1200, 400)),
            ).shoot(id)
        }
        assertNull(answer, "the tap still flew")
        assertEquals(4, calls.size, "3x, 2x, 1x, then the wrapped pass")
        assertEquals(3, sources.last().split('\n').size, "the retry wrapped at 100 columns")
        assertEquals(1, uploaded.size)
    }

    @Test
    fun `silicon exiting zero without a file is a failed render, not an upload`() {
        // MEASURED 25/11: a missing input makes silicon exit 0 and write
        // NOTHING — the exit code alone lied and the tap died in the upload
        val shots = PngShots()
        val id = shots.register(PngRender.Shot("ls", "nu"))
        val uploaded = mutableListOf<File>()
        val answer = runBlocking { taps(shots, uploaded = uploaded, writesFile = false).shoot(id) }
        assertTrue(answer!!.contains("silicon"), "the miss names the renderer: $answer")
        assertTrue(uploaded.isEmpty(), "no file, no upload")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the temp files die")
    }
}
