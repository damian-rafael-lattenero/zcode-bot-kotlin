package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.FeedVerbosity
import dev.lattenero.bot.channel.VerbositySetting
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import kap.fs.AtomicFile

private val logger = KotlinLogging.logger {}

/**
 * The /verbosity level's FILE-BACKED store — the daemon's edge (policy §7:
 * the publisher reads the setting PER TICK through the seam, it never
 * reads files; THIS class is the only one that does). One line, the
 * canonical level name; the owner's choice SURVIVES the daemon's
 * restarts — a nuclear must not reset his verbosity. The write is
 * kap-fs's AtomicFile (pid-suffixed tmp, fsync, atomic replace).
 */
class FileVerbositySetting(private val file: File) : VerbositySetting {

    @Volatile
    private var cached: FeedVerbosity? = null

    override fun current(): FeedVerbosity {
        cached?.let { return it }
        val read = try {
            if (file.exists()) FeedVerbosity.of(file.readText().trim()) else null
        } catch (_: IOException) {
            null // unreadable = the default; nothing invented
        } ?: FeedVerbosity.DEFAULT
        cached = read
        return read
    }

    override fun set(level: FeedVerbosity) {
        cached = level // the memory holds even if the disk refuses
        try {
            AtomicFile.writeText(file, level.name)
        } catch (e: IOException) {
            logger.warn(e) { "verbosity persist failed — the level holds in memory: ${e.message}" }
        }
    }
}
