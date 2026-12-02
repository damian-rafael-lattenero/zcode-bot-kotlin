package dev.lattenero.bot.channel

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The feed's batching law (2/12): adjacent PLAIN messages coalesce, the
 * interactive ones keep their own send, and the packing respects the reply
 * cap without ever splitting a message.
 */
class FeedBatchTest {

    @Test
    fun adjacentPlainMessagesBecomeOneRunAndInteractiveOnesStayAlone(): Unit {
        val feed = listOf(
            FeedMessage.of("a"),
            FeedMessage.of("b"),
            FeedMessage("cot", block = 1),
            FeedMessage.of("c"),
        )
        val runs = FeedBatch.runs(feed)
        assertEquals(3, runs.size)
        assertEquals(FeedBatch.Run.Plain(listOf("a", "b")), runs[0])
        assertEquals(FeedBatch.Run.One(feed[2]), runs[1])
        assertEquals(FeedBatch.Run.Plain(listOf("c")), runs[2])
    }

    @Test
    fun packingRespectsTheCapAndNeverSplitsAMessage(): Unit {
        val packed = FeedBatch.pack(listOf("aaa", "bbb", "ccc"), cap = 8)
        // "aaa\n\nbbb" is exactly 8 cp; "ccc" never joins a full page
        assertEquals(listOf("aaa\n\nbbb", "ccc"), packed)
    }
}
