package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.CardBlock
import dev.lattenero.bot.channel.CarbonCard
import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.CarbonText
import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.TurnProse
import dev.lattenero.bot.channel.TurnVoice
import dev.lattenero.bot.contracts.ShadowDecision
import dev.lattenero.bot.daemon.send.SendLeg
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CarbonLane — the born-image lane's laws: one page is one photo, a paged
 * body without buttons is ONE album, buttons demand the last page as its
 * own photo, and a failure falls back to text only when NOTHING flew.
 */
class CarbonLaneTest {

    private val dir: File = Files.createTempDirectory("carbon-lane-test").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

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

    private fun press(
        writes: Boolean = true,
        exit: Int = 0,
        sources: MutableList<String> = mutableListOf(),
    ): PngPress = PngPress(
        exec = { argv ->
            sources += File(argv.last()).readText() // read BEFORE the temp dies
            if (writes) File(argv[argv.indexOf("--output") + 1]).writeBytes(pngOf(800, 400))
            exit
        },
        tmpDir = dir,
        clock = { 1_000L },
    )

    private fun response(id: Long): JsonObject = buildJsonObject {
        put("result", buildJsonObject { put("message_id", id) })
    }

    private fun lane(
        press: PngPress = press(),
        photos: MutableList<Map<String, String>> = mutableListOf(),
        albums: MutableList<List<File>> = mutableListOf(),
        failFirst: Boolean = false,
    ): CarbonLane {
        var calls = 0 // the test fixture: a plain counter, not production state
        return CarbonLane(
            press = press,
            upload = { fields, file ->
                calls++
                if (failFirst && calls == 1) throw IllegalStateException("boom")
                assertTrue(file.exists(), "the photo exists before the upload")
                photos += fields
                response(100L + calls)
            },
            uploadAlbum = { fields, files ->
                albums += files
                response(200L)
            },
            chatId = { "555" },
        )
    }

    private fun card(lines: Int): CarbonCard = CarbonCard(
        CarbonDoc(
            title = null,
            blocks = listOf(CardBlock.Code((1..lines).joinToString("\n") { "line $it" }, "text")),
        ),
        language = "text",
    )

    @Test
    fun `one page flies as one photo with the buttons and the loud flag`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val markup = buildJsonObject { put("inline_keyboard", "x") }
        val id = runBlocking { lane(photos = photos).send(card(3), loud = true, markup = markup) }
        assertEquals(101L, id)
        assertEquals(1, photos.size)
        assertEquals("555", photos.single()["chat_id"])
        assertEquals("false", photos.single()["disable_notification"], "loud means the phone rings")
        assertNotNull(photos.single()["reply_markup"], "the buttons ride the photo")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "the temp page dies after the upload")
    }

    @Test
    fun `a paged body without buttons flies as one album`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val albums = mutableListOf<List<File>>()
        runBlocking { lane(photos = photos, albums = albums).send(card(121), loud = false, markup = null) }
        assertEquals(1, albums.size, "121 lines = two pages, one album")
        assertEquals(2, albums.single().size)
        assertTrue(photos.isEmpty(), "a paged body never rides sendPhoto")
    }

    @Test
    fun `buttons on a paged body ride the last page as its own photo`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val albums = mutableListOf<List<File>>()
        val markup = buildJsonObject { put("inline_keyboard", "x") }
        runBlocking { lane(photos = photos, albums = albums).send(card(241), loud = false, markup = markup) }
        assertEquals(1, albums.size, "pages 1-2 ride the album")
        assertEquals(1, photos.size, "the buttoned last page is its own photo")
        assertNotNull(photos.single()["reply_markup"], "the feedback row stays on the last page")
    }

    @Test
    fun `two pages with buttons are two photos - an album needs two and a keyboard needs one`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val albums = mutableListOf<List<File>>()
        val markup = buildJsonObject { put("inline_keyboard", "x") }
        runBlocking { lane(photos = photos, albums = albums).send(card(121), loud = false, markup = markup) }
        assertEquals(2, photos.size)
        assertTrue(albums.isEmpty())
        assertNull(photos.first()["reply_markup"], "only the last page wears the row")
        assertNotNull(photos.last()["reply_markup"])
    }

    @Test
    fun `a failed render answers nothing so the caller can speak the text`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val id = runBlocking { lane(press(writes = false), photos = photos).send(card(3), loud = false, null) }
        assertNull(id)
        assertTrue(photos.isEmpty(), "no image, no upload")
        assertTrue(dir.listFiles().orEmpty().isEmpty(), "a failed press leaves no temp")
    }

    @Test
    fun `a failed first upload answers nothing - the text fallback may speak`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val id = runBlocking { lane(photos = photos, failFirst = true).send(card(3), loud = false, null) }
        assertNull(id)
        assertTrue(photos.isEmpty())
    }

    @Test
    fun `a born body pages whole - no line stays behind for a text above`(): Unit = runBlocking {
        // the tap's 400-line cap says «in the text above» — a born image has
        // no text above, so the carbon lane pages the WHOLE body
        val sources = mutableListOf<String>()
        val albums = mutableListOf<List<File>>()
        lane(press(sources = sources), albums = albums).send(card(500), loud = false, null)
        assertEquals(5, albums.single().size, "500 lines = 5 pages of at most ${PngRender.PAGE_LINES}")
        assertTrue(sources.any { "line 500" in it }, "the last line reached silicon")
        assertTrue(sources.none { "more lines" in it }, "no truncation note on a born image")
    }

    @Test
    fun `a blank card never reaches silicon`(): Unit {
        val id = runBlocking { lane().send(CarbonCard(CarbonDoc(title = null, blocks = emptyList())), loud = false, null) }
        assertNull(id)
    }

    @Test
    fun `the leg falls back to the text decision when the render fails`(): Unit {
        val tame = mutableListOf<String>()
        val inner = object : SendLeg {
            override suspend fun deliver(decision: ShadowDecision, loud: Boolean) {
                tame += decision.text
            }
        }
        val leg = CarbonLeg(inner, lane(press(writes = false)))
        runBlocking { leg.deliver(decision("🔔 done"), loud = true) }
        assertEquals(listOf("🔔 done"), tame, "the words always arrive")
    }

    @Test
    fun `the leg paints the notice when the render flies`(): Unit {
        val tame = mutableListOf<String>()
        val photos = mutableListOf<Map<String, String>>()
        val inner = object : SendLeg {
            override suspend fun deliver(decision: ShadowDecision, loud: Boolean) {
                tame += decision.text
            }
        }
        val leg = CarbonLeg(inner, lane(photos = photos))
        runBlocking { leg.deliver(decision("🔔 done"), loud = false) }
        assertTrue(tame.isEmpty(), "the image IS the message")
        assertEquals(1, photos.size)
    }

    @Test
    fun `the card builder feeds the lane - a digest paints through`(): Unit {
        val photos = mutableListOf<Map<String, String>>()
        val card = CarbonText.digest(
            TurnVoice(listOf(TurnProse("The mirror now paints its digest."))),
            "the channel speaks in images",
        )
        val id = runBlocking {
            lane(photos = photos).send(CarbonCard(card), loud = false, null)
        }
        assertNotNull(id)
        assertEquals(1, photos.size)
    }

    private fun decision(text: String): ShadowDecision = ShadowDecision(
        ts = 1.0,
        tsIso = "2026-12-03T00:00:00Z",
        watcher = "test",
        decision = "say",
        text = text,
    )
}
